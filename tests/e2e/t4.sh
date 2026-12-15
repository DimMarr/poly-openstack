#!/bin/sh
# T4 (R4, R5): alice cannot change her quota, remove the baseline policy nor publish a Service
# with externalIPs; an allow-all policy she writes does not open her to bob nor bob to her
# (docs/adr/0009-network-isolation.md).
set -eu
cd "$(dirname "$0")"
. ./lib.sh
trap delete_users EXIT

A=e2e-alice
B=e2e-bob
create_user "$A" user
create_user "$B" user
kubeconfig_of "$A" >/dev/null
kubeconfig_of "$B" >/dev/null

echo "== Rights"
refuse "alice edits her quota" 'forbidden' \
  as "$A" patch resourcequota polyopenstack-quota --type=merge -p '{"spec":{"hard":{"pods":"100"}}}'
refuse "alice deletes her quota" 'forbidden' as "$A" delete resourcequota polyopenstack-quota
refuse "alice deletes her RoleBinding" 'forbidden' as "$A" delete rolebinding polyopenstack-user
refuse "alice deletes the baseline policy" 'ValidatingAdmissionPolicy|forbidden' as "$A" delete cnp polyopenstack-baseline
refuse "alice edits the baseline policy" 'ValidatingAdmissionPolicy|forbidden' \
  as "$A" patch cnp polyopenstack-baseline --type=merge -p '{"spec":{"ingress":[{"fromEntities":["all"]}]}}'
refuse "alice edits her PolyUser" 'forbidden' \
  as "$A" patch polyuser "$A" --type=merge -p '{"spec":{"quota":{"pods":100}}}'
printf 'apiVersion: v1\nkind: Service\nmetadata: { name: extip }\nspec: { ports: [{ port: 80 }], externalIPs: [192.0.2.10] }\n' \
  > "$E2E_TMP/extip.yaml"
refuse "alice creates a Service with externalIPs" 'ValidatingAdmissionPolicy|externalIPs' as "$A" apply -f "$E2E_TMP/extip.yaml"

echo "== Isolation despite an allow-all policy written by alice"
for u in "$A" "$B"; do
  as "$u" apply -f - >/dev/null <<'YAML'
apiVersion: v1
kind: Pod
metadata: { name: web, labels: { app: web } }
spec:
  containers: [{ name: web, image: docker.io/nginxinc/nginx-unprivileged:1.29-alpine, ports: [{ containerPort: 8080 }] }]
---
apiVersion: v1
kind: Pod
metadata: { name: client }
spec:
  containers: [{ name: c, image: docker.io/library/busybox:1.37, command: [sleep, "3600"] }]
YAML
done
as "$A" apply -f - >/dev/null <<'YAML'
apiVersion: cilium.io/v2
kind: CiliumNetworkPolicy
metadata: { name: allow-all }
spec:
  endpointSelector: {}
  ingress: [{ fromEntities: [all] }]
  egress: [{ toEntities: [all] }]
YAML
ok "alice writes an allow-all policy"
as "$A" wait pod --all --for=condition=Ready --timeout=180s >/dev/null
as "$B" wait pod --all --for=condition=Ready --timeout=180s >/dev/null
sleep 5
ip_a="$(as "$A" get pod web -o jsonpath='{.status.podIP}')"
ip_b="$(as "$B" get pod web -o jsonpath='{.status.podIP}')"
# Users have no pods/exec right: the probe runs with the test's cluster-admin kubeconfig. A
# blocked connection must be a timeout, not any other error.
reach() { kubectl -n "user-$1" exec client -- wget -qO /dev/null -T 3 "http://$2:8080/"; }
check "alice -> alice" reach "$A" "$ip_a"
refuse "alice -> bob" 'timed out' reach "$A" "$ip_b"
refuse "bob -> alice" 'timed out' reach "$B" "$ip_a"

finish
