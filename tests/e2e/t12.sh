#!/bin/sh
# T12 (R16): the API is stateless. Every replica returns the same lists for the same session, and
# deleting an API pod while the console is in use loses nothing: no failed request (one retry
# allowed, as the console does), the session survives, the data is unchanged.
set -eu
cd "$(dirname "$0")"
. ./lib.sh

A="e2e-t12-$RUN_ID"
PF_PID=""
cleanup() { [ -n "$PF_PID" ] && kill "$PF_PID" 2>/dev/null; delete_users; }
trap cleanup EXIT

api_login admin admin "$(admin_password)"
api_create_user "$A" user
api_login alice "$A" "e2e-password-$A"
kubeconfig_of "$A" >/dev/null
for p in one two; do
  as "$A" -n "user-$A" run "e2e-$p" --image=registry.k8s.io/pause:3.10 --restart=Never >/dev/null
done
as "$A" -n "user-$A" wait pod --all --for=condition=Ready --timeout=120s >/dev/null

names() { body '[.[].name] | join(",")'; }
status_is "pods listed through the console" 200 alice GET /pods
expected="$(names)"
equals "list content" "e2e-one,e2e-two" "$expected"

echo "== Each replica answers the same"
replicas="$(kubectl -n "$SYSTEM_NS" get pods -l app.kubernetes.io/name=polyopenstack-api \
  --field-selector=status.phase=Running -o jsonpath='{.items[*].metadata.name}')"
equals "replicas running" 2 "$(echo "$replicas" | wc -w | tr -d ' ')"
token="$(session_token alice)"
port=18080
for r in $replicas; do
  kubectl -n "$SYSTEM_NS" port-forward "pod/$r" "$port:8080" >/dev/null 2>&1 &
  PF_PID=$!
  i=0; until curl -s -o /dev/null "http://127.0.0.1:$port/q/health/live" || [ $i -ge 20 ]; do sleep 0.5; i=$((i + 1)); done
  st="$(curl -s -o "$E2E_TMP/body" -w '%{http_code}' -H "Cookie: $COOKIE=$token" "http://127.0.0.1:$port/api/v1/pods")"
  equals "replica $r: same session, same list" "200 $expected" "$st $(names)"
  kill "$PF_PID"; wait "$PF_PID" 2>/dev/null || true; PF_PID=""
  port=$((port + 1))
done

echo "== Deleting an API pod during use"
victim="$(echo "$replicas" | cut -d' ' -f1)"
kubectl -n "$SYSTEM_NS" delete pod "$victim" --wait=false >/dev/null
failures=0; n=0
while [ $n -lt 40 ]; do
  st="$(api alice GET /pods)"
  [ "$st" = 200 ] || st="$(api alice GET /pods)"
  if [ "$st" != 200 ] || [ "$(names)" != "$expected" ]; then failures=$((failures + 1)); fi
  n=$((n + 1)); sleep 0.5
done
equals "failed requests out of $n while $victim terminates" 0 "$failures"
status_is "the session survived" 200 alice GET /me
kubectl -n "$SYSTEM_NS" rollout status deploy/polyopenstack-api --timeout=180s >/dev/null
status_is "after the rollout" 200 alice GET /pods
equals "same list after the rollout" "$expected" "$(names)"

finish
