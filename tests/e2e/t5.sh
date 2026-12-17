#!/bin/sh
# T5 (R3, R6): exceeding the quota gives 409 QUOTA_EXCEEDED with a readable message, on both paths
# of docs/adr/0011: the VM count is refused synchronously by Kubernetes, the memory of the
# virt-launcher pod by the API's pre-flight check, before anything is created.
set -eu
cd "$(dirname "$0")"
. ./lib.sh
trap delete_users EXIT

A="e2e-alice-$RUN_ID"
B="e2e-bob-$RUN_ID"
ssh-keygen -q -t ed25519 -N '' -C t5 -f "$E2E_TMP/id" >/dev/null

api_login admin admin "$(admin_password)"
# Ample storage: only the VM count can refuse her second VM.
api_create_user "$A" user '{"vms": 1, "storage": "20Gi"}'
api_create_user "$B" user '{"memory": "1Gi"}'
api_login alice "$A" "e2e-password-$A"
api_login bob "$B" "e2e-password-$B"

echo "== VM count (synchronous, refused by Kubernetes)"
status_is "alice creates her only VM" 201 alice POST /vms "$(vm_body one alpine-3-23 polyopenstack-small "$E2E_TMP/id.pub")"
st="$(api alice POST /vms "$(vm_body two alpine-3-23 polyopenstack-small "$E2E_TMP/id.pub")")"
equals "a second VM is refused" "409 QUOTA_EXCEEDED kubernetes" "$st $(body .code) $(body .details.source)"
case "$(body .message)" in
  "Quota dépassé : machines virtuelles demandé 1, utilisé 1, limite 1"*) ok "message: $(body .message)" ;;
  *) ko "unclear message: $(body)" ;;
esac
equals "only one VM exists" "one" "$(kubectl -n "user-$A" get vm -o jsonpath='{.items[*].metadata.name}')"

echo "== Memory (pre-flight, nothing created)"
st="$(api bob POST /vms "$(vm_body big alpine-3-23 polyopenstack-large "$E2E_TMP/id.pub")")"
equals "a 2Gi VM does not fit 1Gi" "409 QUOTA_EXCEEDED preflight" "$st $(body .code) $(body .details.source)"
case "$(body .message)" in
  "Quota dépassé : mémoire demandé "*", utilisé "*", limite 1Gi"*) ok "message: $(body .message)" ;;
  *) ko "unclear message: $(body)" ;;
esac
equals "no VM nor disk was created" "" \
  "$(kubectl -n "user-$B" get vm,dv,pvc -o name 2>/dev/null)"

status_is "alice deletes her VM" 204 alice DELETE /vms/one
finish
