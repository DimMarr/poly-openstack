#!/bin/sh
# T1 (R1, R2, R7): an account is materialised by the controller and removed without leftovers.
# Also covers the PolyUser validation, quota updates, suspension and admin accounts (M2).
set -eu
cd "$(dirname "$0")"
. ./lib.sh
trap delete_users EXIT

A=e2e-alice
ADMIN=e2e-root
NS="user-$A"

echo "== Validation of PolyUser at admission"
invalid() { # description manifest-spec name
  printf 'apiVersion: polyopenstack.polytech.fr/v1\nkind: PolyUser\nmetadata: { name: "%s" }\nspec: %s\n' "$3" "$2" > "$E2E_TMP/invalid.yaml"
  refuse "$1" 'invalid|must be|should|Unsupported' kubectl apply --dry-run=server -f "$E2E_TMP/invalid.yaml"
}
invalid "name ending with '-'" '{ role: user }' e2e-bad-
invalid "name too long" '{ role: user }' e2e-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
invalid "unknown role" '{ role: root }' e2e-x
invalid "negative VM count" '{ role: user, quota: { vms: -1 } }' e2e-x
invalid "malformed memory" '{ role: user, quota: { memory: 2GB } }' e2e-x

echo "== User account"
create_user "$A" user '{ vms: 1, memory: 1Gi }'
equals "status.namespace" "$NS" "$(kubectl get polyuser "$A" -o jsonpath='{.status.namespace}')"
equals "conditions all True" "True True True True True" \
  "$(kubectl get polyuser "$A" -o jsonpath='{range .status.conditions[*]}{.status}{" "}{end}' | sed 's/ $//')"
equals "namespace owner label" "$A" "$(kubectl get ns "$NS" -o jsonpath='{.metadata.labels.polyopenstack\.polytech\.fr/owner}')"
equals "namespace PodSecurity" baseline "$(kubectl get ns "$NS" -o jsonpath='{.metadata.labels.pod-security\.kubernetes\.io/enforce}')"
equals "namespace owned by the PolyUser" PolyUser "$(kubectl get ns "$NS" -o jsonpath='{.metadata.ownerReferences[0].kind}')"
equals "quota: VM count" 1 "$(kubectl -n "$NS" get resourcequota polyopenstack-quota -o jsonpath='{.spec.hard.count/virtualmachines\.kubevirt\.io}')"
equals "quota: memory" 1Gi "$(kubectl -n "$NS" get resourcequota polyopenstack-quota -o jsonpath='{.spec.hard.limits\.memory}')"
equals "quota: no LoadBalancer" 0 "$(kubectl -n "$NS" get resourcequota polyopenstack-quota -o jsonpath='{.spec.hard.services\.loadbalancers}')"
check "LimitRange" kubectl -n "$NS" get limitrange polyopenstack-defaults
equals "RoleBinding subject" polyopenstack:$A "$(kubectl -n "$NS" get rolebinding polyopenstack-user -o jsonpath='{.subjects[0].name}')"
check "image clone RoleBinding" kubectl -n polyopenstack-images get rolebinding "polyopenstack-image-clone-$A"
check "tenant CCNP" kubectl get ciliumclusterwidenetworkpolicy "polyopenstack-tenant-$A"
equals "baseline CNP protected" true "$(kubectl -n "$NS" get cnp polyopenstack-baseline -o jsonpath='{.metadata.labels.polyopenstack\.polytech\.fr/protected}')"

echo "== Kubeconfig (R2)"
kubeconfig_of "$A" >/dev/null
equals "identity" "polyopenstack:$A polyopenstack:users" \
  "$(as "$A" auth whoami -o jsonpath='{.status.userInfo.username} {.status.userInfo.groups[0]}')"
equals "default namespace" "$NS" "$(kubectl config view --kubeconfig "$E2E_TMP/$A.kubeconfig" -o jsonpath='{.contexts[0].context.namespace}')"
check "lists pods in its namespace" as "$A" get pods
check "certificateNotAfter in status" test -n "$(kubectl get polyuser "$A" -o jsonpath='{.status.certificateNotAfter}')"
equals "CSR deleted" "" "$(kubectl get csr -l polyopenstack.polytech.fr/owner="$A" -o name)"

echo "== Quota change"
kubectl patch polyuser "$A" --type=merge -p '{"spec":{"quota":{"memory":"1536Mi"}}}' >/dev/null
sleep 3
equals "quota updated" 1536Mi "$(kubectl -n "$NS" get resourcequota polyopenstack-quota -o jsonpath='{.spec.hard.limits\.memory}')"

echo "== Suspension"
kubectl patch polyuser "$A" --type=merge -p '{"spec":{"suspended":true}}' >/dev/null
sleep 3
refuse "suspended: no right in its namespace" 'forbidden' as "$A" get pods
kubectl patch polyuser "$A" --type=merge -p '{"spec":{"suspended":false}}' >/dev/null
sleep 3
check "reinstated" as "$A" get pods

echo "== Admin account (R7)"
create_user "$ADMIN" admin
equals "no namespace" "" "$(kubectl get polyuser "$ADMIN" -o jsonpath='{.status.namespace}')"
equals "ClusterRoleBinding" polyopenstack-admin "$(kubectl get clusterrolebinding "polyopenstack-admin-$ADMIN" -o jsonpath='{.roleRef.name}')"
kubeconfig_of "$ADMIN" >/dev/null
equals "admin identity" "polyopenstack:$ADMIN polyopenstack:admins" \
  "$(as "$ADMIN" auth whoami -o jsonpath='{.status.userInfo.username} {.status.userInfo.groups[0]}')"
check "admin lists pods in every namespace" as "$ADMIN" get pods -A
check "admin lists pods of a user" as "$ADMIN" -n "$NS" get pods

echo "== Deletion leaves nothing behind"
kubectl delete polyuser "$A" "$ADMIN" --wait=true --timeout=120s >/dev/null
kubectl wait namespace "$NS" --for=delete --timeout=120s >/dev/null 2>&1 || true
check "namespace deleted" sh -c "! kubectl get namespace $NS"
check "CCNP deleted" sh -c "! kubectl get ciliumclusterwidenetworkpolicy polyopenstack-tenant-$A"
check "image clone RoleBinding deleted" sh -c "! kubectl -n polyopenstack-images get rolebinding polyopenstack-image-clone-$A"
check "admin ClusterRoleBinding deleted" sh -c "! kubectl get clusterrolebinding polyopenstack-admin-$ADMIN"
check "admin kubeconfig deleted" sh -c "! kubectl -n $SYSTEM_NS get secret polyopenstack-kubeconfig-$ADMIN"
equals "no CSR left" "" "$(kubectl get csr -l app.kubernetes.io/managed-by=polyopenstack -o name)"

finish
