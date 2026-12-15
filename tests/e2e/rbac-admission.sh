#!/bin/sh
# Checks the chart's RBAC (docs/ARCHITECTURE.md section 9.2) and ValidatingAdmissionPolicies
# (section 10.1) on an installed cluster, without the PolyUser controller: it binds
# polyopenstack-user in a scratch namespace exactly as the controller will, then asks the API
# server with `kubectl auth can-i` and server-side dry runs. Needs a cluster-admin kubeconfig.
# Creates and deletes the namespaces e2e-rbac and e2e-rbac-other.
set -eu

NS=e2e-rbac
OTHER=e2e-rbac-other
IMAGES=polyopenstack-images
USER_ARGS="--as=polyopenstack:e2e-rbac --as-group=polyopenstack:users"
passed=0; failed=0

cleanup() { kubectl delete namespace "$NS" "$OTHER" --ignore-not-found --wait=false >/dev/null; }
trap cleanup EXIT

ok()   { passed=$((passed + 1)); }
ko()   { failed=$((failed + 1)); echo "FAIL: $*"; }

# can <yes|no> <verb> <resource[.group]> [namespace] [--subresource=x]: asks the API server with a
# SubjectAccessReview, which, unlike `kubectl auth can-i`, needs no discovery (KubeVirt's
# aggregated subresources and API groups that are not installed, such as snapshots).
can() {
  want="$1" verb="$2" res="$3" ns="${4:-}"; shift 3; [ $# -gt 0 ] && shift
  sub=""
  for a in "$@"; do case "$a" in --subresource=*) sub="${a#--subresource=}" ;; esac; done
  case "$res" in *.*) resource="${res%%.*}" group="${res#*.}" ;; *) resource="$res" group="" ;; esac
  got="$(kubectl create -o jsonpath='{.status.allowed}' -f - 2>/dev/null <<YAML || true
apiVersion: authorization.k8s.io/v1
kind: SubjectAccessReview
spec:
  user: polyopenstack:e2e-rbac
  groups: [polyopenstack:users]
  resourceAttributes: { namespace: "$ns", verb: $verb, group: "$group", resource: $resource, subresource: "$sub" }
YAML
)"
  case "$got" in true) got=yes ;; false) got=no ;; esac
  if [ "$got" = "$want" ]; then ok; else ko "can $verb $res ${ns:+-n $ns} $* = ${got:-error}, expected $want"; fi
}

# refused <description> <manifest>: the user's server-side dry run must be refused by a policy.
refused() {
  # shellcheck disable=SC2086
  if out="$(printf '%s\n' "$2" | kubectl apply -n "$NS" --dry-run=server $USER_ARGS -f - 2>&1)"; then
    ko "$1: accepted"
  else
    case "$out" in *ValidatingAdmissionPolicy*) ok ;; *) ko "$1: refused for another reason: $out" ;; esac
  fi
}

accepted() {
  # shellcheck disable=SC2086
  if out="$(printf '%s\n' "$2" | kubectl apply -n "$NS" --dry-run=server $USER_ARGS -f - 2>&1)"; then ok; else ko "$1: $out"; fi
}

kubectl create namespace "$NS" >/dev/null
kubectl create namespace "$OTHER" >/dev/null
kubectl -n "$NS" create rolebinding polyopenstack-user --clusterrole=polyopenstack-user \
  --user=polyopenstack:e2e-rbac >/dev/null

echo "== RBAC in the user's namespace"
for res in pods services persistentvolumeclaims configmaps secrets deployments.apps; do
  for verb in get list watch create update patch delete; do can yes "$verb" "$res" "$NS"; done
done
can yes get pods "$NS" --subresource=log
can no create pods "$NS" --subresource=exec
can yes update deployments.apps "$NS" --subresource=scale
can no deletecollection deployments.apps "$NS"
for res in events resourcequotas limitranges; do can yes list "$res" "$NS"; done
for verb in create update patch delete; do
  can no "$verb" resourcequotas "$NS"; can no "$verb" limitranges "$NS"
done
for res in virtualmachines.kubevirt.io virtualmachineinstances.kubevirt.io datavolumes.cdi.kubevirt.io \
           ciliumnetworkpolicies.cilium.io volumesnapshots.snapshot.storage.k8s.io; do
  can yes create "$res" "$NS"; can yes delete "$res" "$NS"
done
for sub in start stop restart addvolume removevolume; do
  can yes update virtualmachines.subresources.kubevirt.io "$NS" --subresource="$sub"
done
can no update virtualmachines.subresources.kubevirt.io "$NS" --subresource=migrate
can yes get virtualmachineinstances.subresources.kubevirt.io "$NS" --subresource=vnc
can no create virtualmachineinstancemigrations.kubevirt.io "$NS"
can no create rolebindings.rbac.authorization.k8s.io "$NS"
can no create ciliumclusterwidenetworkpolicies.cilium.io

echo "== Nothing outside the user's namespace (R4)"
for verb in get list create delete; do can no "$verb" pods "$OTHER"; done
can no list pods "" --all-namespaces
can no get namespaces
can no list nodes
can no get polyusers.polyopenstack.polytech.fr
can no create polyusers.polyopenstack.polytech.fr

echo "== Catalog"
can yes list virtualmachineclusterinstancetypes.instancetype.kubevirt.io
can yes list virtualmachineclusterpreferences.instancetype.kubevirt.io
can no create virtualmachineclusterinstancetypes.instancetype.kubevirt.io
can yes list datasources.cdi.kubevirt.io "$IMAGES"
can yes create datavolumes.cdi.kubevirt.io "$IMAGES" --subresource=source
can no create datavolumes.cdi.kubevirt.io "$IMAGES"

echo "== Admission policies"
refused "Service with externalIPs" "apiVersion: v1
kind: Service
metadata: { name: e2e-extip }
spec: { ports: [{ port: 80 }], externalIPs: [192.0.2.10] }"
refused "LoadBalancer Service" "apiVersion: v1
kind: Service
metadata: { name: e2e-lb }
spec: { type: LoadBalancer, ports: [{ port: 80 }] }"
refused "ExternalName Service" "apiVersion: v1
kind: Service
metadata: { name: e2e-extname }
spec: { type: ExternalName, externalName: example.org }"
accepted "NodePort Service" "apiVersion: v1
kind: Service
metadata: { name: e2e-nodeport }
spec: { type: NodePort, ports: [{ port: 80 }] }"

# The controller writes the protected baseline; here the admin does it.
kubectl -n "$NS" apply -f - >/dev/null <<'YAML'
apiVersion: cilium.io/v2
kind: CiliumNetworkPolicy
metadata:
  name: polyopenstack-baseline
  labels: { polyopenstack.polytech.fr/protected: "true" }
spec:
  endpointSelector: {}
  ingress: [{ fromEndpoints: [{}] }]
YAML
# shellcheck disable=SC2086
if out="$(kubectl -n "$NS" delete cnp polyopenstack-baseline --dry-run=server $USER_ARGS 2>&1)"; then
  ko "delete of the protected baseline: accepted"
else
  case "$out" in *ValidatingAdmissionPolicy*) ok ;; *) ko "delete of the baseline refused for another reason: $out" ;; esac
fi
refused "update of the protected baseline" "apiVersion: cilium.io/v2
kind: CiliumNetworkPolicy
metadata: { name: polyopenstack-baseline, labels: { polyopenstack.polytech.fr/protected: \"true\" } }
spec: { endpointSelector: {}, ingress: [{ fromEntities: [all] }] }"
refused "new policy labelled protected" "apiVersion: cilium.io/v2
kind: CiliumNetworkPolicy
metadata: { name: e2e-fake, labels: { polyopenstack.polytech.fr/protected: \"true\" } }
spec: { endpointSelector: {}, ingress: [{ fromEndpoints: [{}] }] }"
accepted "security group policy" "apiVersion: cilium.io/v2
kind: CiliumNetworkPolicy
metadata: { name: sg-web }
spec:
  endpointSelector: { matchLabels: { polyopenstack.polytech.fr/sg-web: \"true\" } }
  ingress: [{ fromEntities: [world], toPorts: [{ ports: [{ port: \"22\", protocol: TCP }] }] }]"

echo "passed=$passed failed=$failed"
[ "$failed" -eq 0 ]
