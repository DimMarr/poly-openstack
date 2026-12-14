#!/bin/sh
# Spikes #3/#5: golden image imported by CDI into a catalog namespace, exposed as a DataSource,
# cloned into another namespace by a VM's dataVolumeTemplates on local-path, and the VM boots.
set -eu
IMG_NS=spike-images
VM_NS=spike-vm
URL="${SPIKE_IMAGE_URL:-https://download.cirros-cloud.net/0.6.3/cirros-0.6.3-x86_64-disk.img}"
cleanup() { kubectl delete namespace "$VM_NS" "$IMG_NS" --wait=false >/dev/null 2>&1 || true; }
trap cleanup EXIT
for ns in "$IMG_NS" "$VM_NS"; do kubectl create namespace "$ns" >/dev/null; done

# KubeVirt creates the VM's DataVolume as the ServiceAccount "default" of the VM namespace, so
# that ServiceAccount (not the end user) needs datavolumes/source in the catalog namespace.
kubectl -n "$IMG_NS" apply -f - >/dev/null <<YAML
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata: { name: clone-source }
rules:
  - apiGroups: [cdi.kubevirt.io]
    resources: [datavolumes/source]
    verbs: [create]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata: { name: clone-source-$VM_NS }
roleRef: { apiGroup: rbac.authorization.k8s.io, kind: Role, name: clone-source }
subjects:
  - { kind: ServiceAccount, name: default, namespace: $VM_NS }
YAML

start=$(date +%s)
kubectl -n "$IMG_NS" apply -f - >/dev/null <<YAML
apiVersion: cdi.kubevirt.io/v1beta1
kind: DataVolume
metadata:
  name: cirros
  annotations:
    # local-path is WaitForFirstConsumer: nothing consumes a golden image, bind it immediately.
    cdi.kubevirt.io/storage.bind.immediate.requested: "true"
spec:
  source: { http: { url: "$URL" } }
  storage: { resources: { requests: { storage: 1Gi } } }
---
apiVersion: cdi.kubevirt.io/v1beta1
kind: DataSource
metadata: { name: cirros }
spec:
  source: { pvc: { namespace: $IMG_NS, name: cirros } }
YAML
kubectl -n "$IMG_NS" wait dv/cirros --for=condition=Ready --timeout=600s >/dev/null
echo "import: $(( $(date +%s) - start ))s"

start=$(date +%s)
kubectl -n "$VM_NS" apply -f - >/dev/null <<YAML
apiVersion: kubevirt.io/v1
kind: VirtualMachine
metadata: { name: vm1 }
spec:
  runStrategy: Always
  dataVolumeTemplates:
    - metadata: { name: vm1-root }
      spec:
        sourceRef: { kind: DataSource, namespace: $IMG_NS, name: cirros }
        storage: { resources: { requests: { storage: 1Gi } } }
  template:
    metadata: { labels: { polyopenstack.polytech.fr/workload: vm1 } }
    spec:
      domain:
        cpu: { cores: 1 }
        memory: { guest: 256Mi }
        devices:
          disks: [{ name: root, disk: { bus: virtio } }]
          interfaces: [{ name: default, masquerade: {} }]
      networks: [{ name: default, pod: {} }]
      volumes: [{ name: root, dataVolume: { name: vm1-root } }]
YAML
# The VMI only exists once the clone is done.
for _ in $(seq 1 120); do kubectl -n "$VM_NS" get vmi vm1 >/dev/null 2>&1 && break; sleep 5; done
kubectl -n "$VM_NS" wait vmi/vm1 --for=jsonpath='{.status.phase}'=Running --timeout=300s >/dev/null
echo "clone+boot: $(( $(date +%s) - start ))s"
kubectl -n "$VM_NS" get dv,pvc,vmi -o wide
pod="$(kubectl -n "$VM_NS" get pod -l kubevirt.io=virt-launcher -o name)"
kubectl -n "$VM_NS" get "$pod" -o jsonpath='launcher requests={.spec.containers[?(@.name=="compute")].resources.requests} limits={.spec.containers[?(@.name=="compute")].resources.limits}{"\n"}'
ip="$(kubectl -n "$VM_NS" get vmi vm1 -o jsonpath='{.status.interfaces[0].ipAddress}')"
# The guest answers ICMP once booted: ping it from a pod of the same namespace.
for _ in $(seq 1 24); do
  if kubectl -n "$VM_NS" run ping --rm -i --restart=Never --image=docker.io/library/busybox:1.37 \
       -- ping -c 2 -W 2 "$ip" >/dev/null 2>&1; then echo "guest $ip answers ping"; echo "RESULT: PASS"; exit 0; fi
  sleep 5
done
echo "RESULT: FAIL (guest $ip does not answer)"; exit 1
