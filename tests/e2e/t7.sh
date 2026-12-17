#!/bin/sh
# T7 (R12, R5): a VM exposed by a NodePort is reachable by SSH from outside once a security group opens
# port 22, without any restart, and never from a pod of bob. Also: a port opened with its exposure,
# the NodePort quota, and exposures deleted with their target (docs/adr/0010, docs/adr/0023).
# Run it from outside the cluster: the test machine is the outside client.
set -eu
cd "$(dirname "$0")"
. ./lib.sh
trap delete_users EXIT

A="e2e-alice-$RUN_ID"
B="e2e-bob-$RUN_ID"
NS="user-$A"
ssh-keygen -q -t ed25519 -N '' -C t7 -f "$E2E_TMP/id" >/dev/null
to() { jq -nc --arg k "$1" --arg n "$2" '{target: {kind: $k, name: $n}}'; }
# outside_ssh <host:port> <command>: from this machine.
outside_ssh() {
  ssh -i "$E2E_TMP/id" -o IdentitiesOnly=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null \
    -o ConnectTimeout=4 -o BatchMode=yes -p "${1##*:}" "alpine@${1%:*}" "$2"
}
outside_http() { curl -sf -o /dev/null --max-time 4 "http://$1/"; }

api_login admin admin "$(admin_password)"
api_create_user "$A" user '{"nodePorts": 2, "memory": "2Gi"}'
api_create_user "$B" user
api_login alice "$A" "e2e-password-$A"
probe_pod "$NS"
probe_pod "user-$B"

echo "== VM exposed, port closed"
status_is "create a VM" 201 alice POST /vms "$(vm_body box alpine-3-23 polyopenstack-small "$E2E_TMP/id.pub")"
wait_vm alice box '.status == "Running" and .ip != null' 600 || ko "the VM did not start"
ip="$(body .ip)"
uid="$(kubectl -n "$NS" get vmi box -o jsonpath='{.metadata.uid}')"
status_is "expose port 22" 201 alice POST /exposures "$(to vm box | jq -c '. + {port: 22}')"
equals "not open yet" false "$(body '.ports[0].open')"
address="$(body '.ports[0].address')"; node="${address%:*}"; port="${address##*:}"
equals "the VM shows the address" "$address" "$(api alice GET /vms/box >/dev/null; body '.externalAddresses[0]')"
end=$(( $(date +%s) + 180 ))
until ssh_banner_from "$NS" "$ip" 22 >/dev/null 2>&1 || [ "$(date +%s)" -gt "$end" ]; do sleep 5; done
reaches "SSH server up (from a pod of alice)" ssh_banner_from "$NS" "$ip" 22
blocked "outside -> $address" outside_ssh "$address" true

echo "== Security group"
status_is "create ssh" 201 alice POST /security-groups '{"name": "ssh", "rules": [{"port": 22}]}'
st="$(api alice POST /security-groups '{"name": "ssh", "rules": [{"port": 22}]}')"
equals "twice" "409 ALREADY_EXISTS" "$st $(body .code)"
status_is "attach it to the running VM" 200 alice POST /security-groups/ssh/attach "$(to vm box)"
equals "effect" LIVE "$(body .effect)"
reaches "SSH from outside" outside_ssh "$address" true
equals "logged in to the VM" alpine "$(outside_ssh "$address" 'id -un' 2>/dev/null)"
becomes "the exposure says open" alice /exposures/box-22 '.ports[0].open'
reaches "alice's pod -> node port" ssh_banner_from "$NS" "$node" "$port"
blocked "bob's pod -> node port" ssh_banner_from "user-$B" "$node" "$port"
blocked "bob's pod -> VM" ssh_banner_from "user-$B" "$ip" 22
st="$(api alice DELETE /security-groups/ssh)"
equals "deleting an attached group is refused" "409 SECURITY_GROUP_IN_USE" "$st $(body .code)"
echo "       $(body .message)"
status_is "rules changed to port 23" 200 alice PUT /security-groups/ssh '{"rules": [{"port": 23}]}'
blocked "outside -> VM" outside_ssh "$address" true
status_is "back to port 22" 200 alice PUT /security-groups/ssh '{"rules": [{"port": 22}]}'
reaches "SSH from outside" outside_ssh "$address" true
status_is "detach it" 200 alice POST /security-groups/ssh/detach "$(to vm box)"
blocked "outside -> VM" outside_ssh "$address" true
equals "the label left the pod" "" "$(kubectl -n "$NS" get pod -l polyopenstack.polytech.fr/sg-ssh -o name)"
equals "same VMI, never restarted" "$uid" "$(kubectl -n "$NS" get vmi box -o jsonpath='{.metadata.uid}')"
equals "no restart required" "" \
  "$(kubectl -n "$NS" get vm box -o jsonpath='{.status.conditions[?(@.type=="RestartRequired")].status}')"
status_is "delete it" 204 alice DELETE /security-groups/ssh

echo "== Deployment exposed and opened in one call"
status_is "create web" 201 alice POST /workloads '{"name": "web", "kind": "Deployment",
  "image": "docker.io/nginxinc/nginx-unprivileged:1.29-alpine", "memory": "64Mi", "ports": [{"port": 8080}]}'
becomes "web is running" alice /workloads/web '.status == "Running"'
pod="$(body '.pods[0].name')"
status_is "expose 8080 and open it" 201 alice POST /exposures "$(to workload web | jq -c '. + {port: 8080, openPort: true}')"
equals "open, with its group" "true web-8080" "$(body '.ports[0].open') $(body .securityGroup)"
web="$(body '.ports[0].address')"
reaches "HTTP from outside" outside_http "$web"
blocked "bob's pod -> node port" http_from "user-$B" "$web"
equals "same pod, not replaced" "$pod" "$(api alice GET /workloads/web >/dev/null; body '[.pods[].name] | join(" ")')"
st="$(api alice POST /exposures "$(to workload web | jq -c '. + {port: 9090, openPort: true}')")"
equals "a third node port exceeds the quota" "409 QUOTA_EXCEEDED kubernetes" "$st $(body .code) $(body .details.source)"
echo "       $(body .message)"
equals "no group left behind" "web-8080" "$(api alice GET /security-groups >/dev/null; body '[.[].name] | join(" ")')"
status_is "delete the exposure" 204 alice DELETE /exposures/web-8080
blocked "outside -> web" outside_http "$web"
equals "its group is deleted" 0 "$(api alice GET /security-groups >/dev/null; body length)"

echo "== Exposures deleted with their target"
status_is "expose web again" 201 alice POST /exposures "$(to workload web | jq -c '. + {port: 8080, openPort: true}')"
status_is "delete web" 204 alice DELETE /workloads/web
status_is "delete the VM" 204 alice DELETE /vms/box
becomes "no exposure left" alice /exposures 'length == 0' 120
becomes "no group left" alice /security-groups 'length == 0' 60

finish
