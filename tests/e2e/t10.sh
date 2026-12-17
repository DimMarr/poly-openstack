#!/bin/sh
# T10 (R11): a volume created through the API, attached to a running VM and used by its guest,
# detached, then attached to a Deployment and to a single pod (docs/adr/0022).
set -eu
cd "$(dirname "$0")"
. ./lib.sh
trap delete_users EXIT

A="e2e-alice-$RUN_ID"
NS="user-$A"
IMAGE=docker.io/library/nginx:1.29-alpine
ssh-keygen -q -t ed25519 -N '' -C t10 -f "$E2E_TMP/id" >/dev/null
to() { jq -nc --arg k "$1" --arg n "$2" '{target: {kind: $k, name: $n}}'; }
in_web() { kubectl -n "$NS" exec deployment/web -- sh -c "$1"; }

api_login admin admin "$(admin_password)"
api_create_user "$A" user '{"storage": "8Gi", "memory": "2Gi"}'
api_login alice "$A" "e2e-password-$A"

echo "== Volume"
st="$(api alice POST /volumes '{"name": "huge", "size": "9Gi"}')"
equals "9Gi do not fit the storage quota" "409 QUOTA_EXCEEDED" "$st $(body .code)"
echo "       $(body .message)"
status_is "create data" 201 alice POST /volumes '{"name": "data", "size": "1Gi"}'
becomes "data is available" alice /volumes/data '.status == "Available" and .phase == "Bound"' 120
status_is "create data twice" 409 alice POST /volumes '{"name": "data", "size": "1Gi"}'
equals "the quota counts 1Gi" 1Gi "$(kubectl -n "$NS" get pvc data -o jsonpath='{.spec.resources.requests.storage}')"

echo "== Running VM (hotplug)"
ssh_client "$NS" "$E2E_TMP/id"
status_is "create a VM" 201 alice POST /vms "$(vm_body box alpine-3-23 polyopenstack-small "$E2E_TMP/id.pub")"
wait_vm alice box '.status == "Running" and .ip != null' 600 || ko "the VM did not start"
ip="$(body .ip)"
uid="$(kubectl -n "$NS" get vmi box -o jsonpath='{.metadata.uid}')"
guest_ssh alpine "$ip" 'ls /dev/vd?' > "$E2E_TMP/before" || ko "no SSH"
status_is "attach data" 200 alice POST /volumes/data/attach "$(to vm box)"
equals "effect" HOTPLUG "$(body .effect)"
becomes "attached to the VM" alice /volumes/data '.status == "InUse" and .usedBy == [{kind: "vm", name: "box"}]' 120
guest_ssh alpine "$ip" 'ls /dev/vd?' > "$E2E_TMP/after" || true
disk="$(comm -13 "$E2E_TMP/before" "$E2E_TMP/after")"
if [ -n "$disk" ]; then ok "the guest sees the new disk $disk"; else ko "no new disk in the guest"; fi
equals "the guest writes to it" hello \
  "$(guest_ssh alpine "$ip" "echo hello | doas dd of=$disk conv=fsync 2>/dev/null; doas head -c 5 $disk")"
equals "same VMI, no restart" "$uid" "$(kubectl -n "$NS" get vmi box -o jsonpath='{.metadata.uid}')"
st="$(api alice DELETE /volumes/data)"
equals "deleting a used volume is refused" "409 VOLUME_IN_USE" "$st $(body .code)"
echo "       $(body .message)"

status_is "stop the VM" 204 alice POST /vms/box/stop
wait_vm alice box '.status == "Stopped"' 180 || ko "the VM did not stop"
status_is "start it" 204 alice POST /vms/box/start
wait_vm alice box '.status == "Running" and .ip != null' 300 || ko "the VM did not start again"
ip="$(body .ip)"
becomes "data is attached again" alice /volumes/data '.status == "InUse"' 120
equals "its content is kept" hello "$(guest_ssh alpine "$ip" "doas head -c 5 $disk")"
status_is "detach data from the running VM" 200 alice POST /volumes/data/detach "$(to vm box)"
becomes "data is available" alice /volumes/data '.status == "Available"' 120
if guest_ssh alpine "$ip" "test ! -e $disk" >/dev/null; then ok "the disk left the guest"; else ko "the guest still has $disk"; fi

echo "== Volume made with kubectl"
kubectl -n "$NS" apply -f - >/dev/null <<YAML
apiVersion: v1
kind: PersistentVolumeClaim
metadata: { name: plain }
spec: { accessModes: [ReadWriteOnce], resources: { requests: { storage: 64Mi } } }
YAML
st="$(api alice POST /volumes/plain/attach "$(to vm box)")"
equals "refused on a running VM" "409 INVALID_STATE" "$st $(body .code)"
status_is "stop the VM" 204 alice POST /vms/box/stop
wait_vm alice box '.status == "Stopped"' 180 || ko "the VM did not stop"
status_is "attached to the stopped VM" 200 alice POST /volumes/plain/attach "$(to vm box)"
status_is "start it" 204 alice POST /vms/box/start
if wait_vm alice box '.status == "Running" and .ip != null' 300; then ok "the VM starts with it"; else ko "the VM does not start"; fi
st="$(api alice POST /volumes/plain/detach "$(to vm box)")"
equals "detaching needs a stopped VM too" "409 INVALID_STATE" "$st $(body .code)"
status_is "delete the VM" 204 alice DELETE /vms/box
wait_vm_gone alice box || ko "the VM is still there"
becomes "plain is kept, free" alice /volumes/plain '.status == "Available"'

echo "== Deployment"
status_is "create web" 201 alice POST /workloads "$(jq -nc --arg i "$IMAGE" '{name: "web", kind: "Deployment", image: $i, memory: "64Mi"}')"
becomes "web is running" alice /workloads/web '.status == "Running"'
status_is "attach data on /data" 200 alice POST /volumes/data/attach "$(to workload web | jq -c '. + {mountPath: "/data"}')"
equals "effect" ROLLOUT "$(body .effect)"
becomes "rolled out" alice /workloads/web '.status == "Running" and (.pods | length == 1) and .volumes == [{name: "data", mountPath: "/data"}]'
equals "the container sees an empty directory, not the VM disk" "" "$(in_web 'ls -A /data')"
in_web 'echo kept > /data/file'
st="$(api alice POST /workloads "$(jq -nc --arg i "$IMAGE" '{name: "two", kind: "Pod", image: $i, volumes: [{name: "data"}]}')")"
equals "a second workload cannot take it" "409 VOLUME_IN_USE" "$st $(body .code)"
status_is "detach" 200 alice POST /volumes/data/detach "$(to workload web)"
becomes "free once the old pod is gone" alice /volumes/data '.status == "Available"'
status_is "detach again" 409 alice POST /volumes/data/detach "$(to workload web)"

echo "== Single pod"
status_is "create one" 201 alice POST /workloads "$(jq -nc --arg i "$IMAGE" '{name: "one", kind: "Pod", image: $i, memory: "32Mi"}')"
becomes "one is running" alice /workloads/one '.status == "Running"'
status_is "attach data" 200 alice POST /volumes/data/attach "$(to workload one)"
equals "effect" RECREATED "$(body .effect)"
becomes "running again" alice /workloads/one '.status == "Running" and .readyReplicas == 1'
equals "the Deployment's file is there" kept "$(kubectl -n "$NS" exec one -- cat /mnt/data/file)"
status_is "delete the pod" 204 alice DELETE /workloads/one
becomes "data is available" alice /volumes/data '.status == "Available"'

status_is "delete data" 204 alice DELETE /volumes/data
becomes "deleted, not created again" alice /volumes '[.[].name] == ["plain"]'

finish
