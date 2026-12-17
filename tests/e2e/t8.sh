#!/bin/sh
# T8 (R8, R10, R14): one VM per catalog image, launched through the API with an SSH key, reachable
# by SSH from a pod of the same namespace as the image's default user; then stop, start, restart
# and delete. VMs run one after the other: the course node has room for few of them.
set -eu
cd "$(dirname "$0")"
. ./lib.sh
trap delete_users EXIT

A="e2e-alice-$RUN_ID"
NS="user-$A"
ssh-keygen -q -t ed25519 -N '' -C t8 -f "$E2E_TMP/id" >/dev/null

api_login admin admin "$(admin_password)"
api_create_user "$A" user
api_login alice "$A" "e2e-password-$A"

echo "== Catalog"
status_is "alice lists the flavors" 200 alice GET /flavors
equals "only Poly-OpenStack flavors" "polyopenstack-small polyopenstack-medium polyopenstack-large" "$(body '[.[].name] | join(" ")')"
status_is "alice lists the images" 200 alice GET /images
images="$(body '[.[] | select(.ready) | .name + "=" + .defaultUser] | join(" ")')"
equals "both images are ready" 2 "$(body '[.[] | select(.ready)] | length')"

# SSH client pod in alice's namespace, holding the private key (created as cluster admin).
kubectl -n "$NS" create secret generic t8-key --from-file=id="$E2E_TMP/id" >/dev/null
kubectl -n "$NS" apply -f - >/dev/null <<YAML
apiVersion: v1
kind: Pod
metadata: { name: t8-ssh }
spec:
  automountServiceAccountToken: false
  containers:
    - name: ssh
      image: docker.io/library/alpine:3.23
      command: [sh, -c, "apk add --no-cache openssh-client >/dev/null && cp /key/id /root/id && chmod 600 /root/id && sleep 3600"]
      volumeMounts: [{ name: key, mountPath: /key }]
  volumes: [{ name: key, secret: { secretName: t8-key } }]
YAML
kubectl -n "$NS" wait pod/t8-ssh --for=condition=Ready --timeout=120s >/dev/null

# guest_ssh <user> <ip> <command>: runs a command in the guest, retrying while it boots.
guest_ssh() {
  for _ in $(seq 1 36); do
    if out="$(kubectl -n "$NS" exec t8-ssh -- ssh -i /root/id -o StrictHostKeyChecking=no \
         -o UserKnownHostsFile=/dev/null -o ConnectTimeout=5 -o BatchMode=yes "$1@$2" "$3" 2>/dev/null)"; then
      echo "$out"; return 0
    fi
    sleep 5
  done
  return 1
}

for entry in $images; do
  image="${entry%%=*}"; login="${entry#*=}"; vm="t8-$image"
  echo "== $image (user $login)"
  status_is "create $vm" 201 alice POST /vms "$(vm_body "$vm" "$image" polyopenstack-small "$E2E_TMP/id.pub")"
  if wait_vm alice "$vm" '.status == "Running" and .ip != null and .node != null' 900; then
    ok "running: ip $(body .ip), node $(body .node)"
  else ko "$vm did not start"; continue; fi
  equals "no problem reported" null "$(body .problem)"
  ip="$(body .ip)"
  if who="$(guest_ssh "$login" "$ip" 'id -un')" && [ "$who" = "$login" ]; then
    ok "SSH key injected: logged in as $who"
  else ko "SSH to $login@$ip failed"; fi
  equals "launcher pod labelled with the workload" 1 \
    "$(kubectl -n "$NS" get pod -l "kubevirt.io=virt-launcher,polyopenstack.polytech.fr/workload=$vm" -o name | wc -l | tr -d ' ')"

  status_is "stop $vm" 204 alice POST "/vms/$vm/stop"
  if wait_vm alice "$vm" '.status == "Stopped"' 180; then ok "stopped (runStrategy $(body .runStrategy))"; else ko "$vm did not stop"; fi
  status_is "stop again is refused" 409 alice POST "/vms/$vm/stop"
  status_is "start $vm" 204 alice POST "/vms/$vm/start"
  if wait_vm alice "$vm" '.status == "Running" and .ip != null' 300; then ok "started again"; else ko "$vm did not start again"; fi
  uid="$(kubectl -n "$NS" get vmi "$vm" -o jsonpath='{.metadata.uid}')"
  status_is "restart $vm" 204 alice POST "/vms/$vm/restart"
  restarted=false
  for _ in $(seq 1 60); do
    now="$(kubectl -n "$NS" get vmi "$vm" -o jsonpath='{.metadata.uid}' 2>/dev/null || true)"
    if [ -n "$now" ] && [ "$now" != "$uid" ] && wait_vm alice "$vm" '.status == "Running" and .ip != null' 300; then restarted=true; break; fi
    sleep 5
  done
  equals "restarted (new VMI)" true "$restarted"
  if guest_ssh "$login" "$(body .ip)" true >/dev/null; then ok "SSH after restart"; else ko "no SSH after restart"; fi

  status_is "delete $vm" 204 alice DELETE "/vms/$vm"
  if wait_vm_gone alice "$vm"; then ok "deleted"; else ko "$vm still listed"; fi
  for _ in $(seq 1 30); do kubectl -n "$NS" get pvc "$vm-root" >/dev/null 2>&1 || break; sleep 3; done
  refuse "root disk deleted with the VM" "not ?found" kubectl -n "$NS" get pvc "$vm-root"
done

echo "== Forged namespace"
st="$(api alice GET "/vms?namespace=kube-system")"
equals "listing VMs elsewhere is refused by Kubernetes" "403 kubernetes" "$st $(body .details.source)"

finish
