#!/bin/sh
# T6 (R5): alice's pods reach each other; alice and bob never do, whatever security groups they attach
# and even if both write an allow-all policy (docs/adr/0009).
set -eu
cd "$(dirname "$0")"
. ./lib.sh
trap delete_users EXIT

A="e2e-alice-$RUN_ID"
B="e2e-bob-$RUN_ID"
IMAGE=docker.io/nginxinc/nginx-unprivileged:1.29-alpine

api_login admin admin "$(admin_password)"
for u in alice bob; do
  if [ "$u" = alice ]; then n="$A"; else n="$B"; fi
  api_create_user "$n" user
  api_login "$u" "$n" "e2e-password-$n"
  kubeconfig_of "$n" >/dev/null
  status_is "$u runs a web server" 201 "$u" POST /workloads "$(jq -nc --arg i "$IMAGE" \
    '{name: "web", kind: "Pod", image: $i, memory: "64Mi", ports: [{port: 8080}]}')"
  becomes "it is running" "$u" /workloads/web '.readyReplicas == 1 and .pods[0].ip != null'
  if [ "$u" = alice ]; then ip_a="$(body '.pods[0].ip')"; else ip_b="$(body '.pods[0].ip')"; fi
  probe_pod "user-$n"
done

isolated() {
  reaches "alice -> alice" http_from "user-$A" "$ip_a:8080"
  reaches "bob -> bob" http_from "user-$B" "$ip_b:8080"
  blocked "alice -> bob" http_from "user-$A" "$ip_b:8080"
  blocked "bob -> alice" http_from "user-$B" "$ip_a:8080"
}

echo "== By default"
isolated

echo "== Both open the port to world with a security group"
for u in alice bob; do
  status_is "$u creates the group" 201 "$u" POST /security-groups '{"name": "web", "rules": [{"port": 8080}]}'
  status_is "$u attaches it" 200 "$u" POST /security-groups/web/attach '{"target": {"kind": "workload", "name": "web"}}'
  equals "effect" LIVE "$(body .effect)"
done
isolated

echo "== Both write an allow-all policy with kubectl"
for n in "$A" "$B"; do
  as "$n" apply -f - >/dev/null <<'YAML'
apiVersion: cilium.io/v2
kind: CiliumNetworkPolicy
metadata: { name: allow-all }
spec:
  endpointSelector: {}
  ingress: [{ fromEntities: [all] }]
  egress: [{ toEntities: [all] }]
YAML
done
sleep 5
isolated

echo "== Protected policies"
status_is "the baseline is not a security group" 404 alice DELETE /security-groups/polyopenstack-baseline
check "it is still there" kubectl -n "user-$A" get cnp polyopenstack-baseline

finish
