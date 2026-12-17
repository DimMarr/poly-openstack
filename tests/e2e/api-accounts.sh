#!/bin/sh
# Accounts through the API (M3, R1, R2): initial admin, sessions, account management, kubeconfig
# download, name reuse, credentials of accounts deleted with kubectl, audit log.
set -eu
cd "$(dirname "$0")"
. ./lib.sh
trap delete_users EXIT

U="e2e-carol-$RUN_ID"
K="e2e-dave-$RUN_ID"

echo "== Initial admin and sessions"
status_is "wrong admin password" 401 - POST /auth/login '{"username":"admin","password":"not-the-password"}'
equals "error code" INVALID_CREDENTIALS "$(body .code)"
api_login admin admin "$(admin_password)"
check "session cookie is HttpOnly" grep -q "^#HttpOnly_.*$COOKIE" "$E2E_TMP/admin.jar"
status_is "admin profile" 200 admin GET /me
equals "admin role" admin "$(body .role)"
status_is "no session" 401 - GET /me

echo "== Account creation"
api_create_user "$U" user '{"vms": 1, "memory": "1Gi"}'
equals "quota written in the PolyUser" 1Gi "$(kubectl get polyuser "$U" -o jsonpath='{.spec.quota.memory}')"
status_is "duplicate name" 409 admin POST /admin/users "{\"name\":\"$U\",\"password\":\"e2e-password-x\"}"
status_is "invalid name" 400 admin POST /admin/users '{"name":"Bad_Name","password":"e2e-password-x"}'
status_is "invalid quota refused by the CRD" 400 admin PATCH "/admin/users/$U" '{"quota":{"memory":"2GB"}}'

echo "== User session, quota, kubeconfig (R2)"
api_login carol "$U" "e2e-password-$U"
status_is "profile" 200 carol GET /me
equals "namespace" "user-$U" "$(body .namespace)"
status_is "quota" 200 carol GET /me/quota
equals "memory limit" 1Gi "$(body '.resources[] | select(.resource == "limits.memory") | .limit')"
status_is "kubeconfig download" 200 carol GET /me/kubeconfig
cp "$E2E_TMP/body" "$E2E_TMP/carol.kubeconfig"
equals "kubectl identity of the downloaded kubeconfig" "polyopenstack:$U" \
  "$(kubectl --kubeconfig "$E2E_TMP/carol.kubeconfig" auth whoami -o jsonpath='{.status.userInfo.username}')"
check "the kubeconfig works in user-$U" kubectl --kubeconfig "$E2E_TMP/carol.kubeconfig" -n "user-$U" get pods
status_is "carol is not admin" 403 carol GET /admin/users

echo "== Changes"
status_is "quota change" 200 admin PATCH "/admin/users/$U" '{"quota":{"vms":2}}'
i=0; until [ "$(kubectl -n "user-$U" get resourcequota polyopenstack-quota -o jsonpath='{.spec.hard.count/virtualmachines\.kubevirt\.io}')" = 2 ] || [ $i -ge 30 ]; do sleep 1; i=$((i + 1)); done
equals "ResourceQuota follows" 2 "$(kubectl -n "user-$U" get resourcequota polyopenstack-quota -o jsonpath='{.spec.hard.count/virtualmachines\.kubevirt\.io}')"
status_is "suspend" 200 admin PATCH "/admin/users/$U" '{"suspended":true}'
status_is "suspended session ends" 401 carol GET /me
status_is "suspended login refused" 403 - POST /auth/login "{\"username\":\"$U\",\"password\":\"e2e-password-$U\"}"
equals "error code" ACCOUNT_SUSPENDED "$(body .code)"
status_is "reactivate with a new password" 200 admin PATCH "/admin/users/$U" '{"suspended":false,"password":"e2e-new-password"}'
status_is "old password refused" 401 - POST /auth/login "{\"username\":\"$U\",\"password\":\"e2e-password-$U\"}"
api_login carol "$U" e2e-new-password
status_is "logout" 204 carol POST /auth/logout
status_is "revoked session" 401 carol GET /me
status_is "self deletion refused" 409 admin DELETE /admin/users/admin

echo "== Deletion and name reuse (ADR 0006)"
status_is "delete" 204 admin DELETE "/admin/users/$U"
i=0; until ! kubectl get polyuser "$U" >/dev/null 2>&1 || [ $i -ge 60 ]; do sleep 1; i=$((i + 1)); done
check "PolyUser gone" sh -c "! kubectl get polyuser $U"
status_is "name reuse refused" 409 admin POST /admin/users "{\"name\":\"$U\",\"password\":\"e2e-password-x\"}"
equals "error code" NAME_RECENTLY_DELETED "$(body .code)"

echo "== Account deleted with kubectl (ADR 0003)"
api_create_user "$K" user
kubectl delete polyuser "$K" --wait=true --timeout=120s >/dev/null
status_is "its password no longer works" 401 - POST /auth/login "{\"username\":\"$K\",\"password\":\"e2e-password-$K\"}"
status_is "its name is reserved" 409 admin POST /admin/users "{\"name\":\"$K\",\"password\":\"e2e-password-x\"}"

echo "== Audit log"
status_is "audit log" 200 admin GET "/admin/audit?username=admin&limit=200"
for action in user.create user.update user.delete; do
  check "audit has $action" sh -c "jq -e '[.entries[] | select(.action == \"$action\")] | length > 0' '$E2E_TMP/body'"
done
check "audit has the refused reuse" sh -c "jq -e '[.entries[] | select(.result == \"NAME_RECENTLY_DELETED\")] | length > 0' '$E2E_TMP/body'"

finish
