# 0021. VM launcher memory limit equal to its request; what the VM pre-flight counts

- Status: Accepted
- Date: 2026-12-17
- Requirements: R3, R6, R8, R10

## Context

The tenant quota sets `requests.memory` and `limits.memory` to the same value
([0011](0011-quotas-and-clear-errors.md)). Since the quota limits memory, KubeVirt's automatic
resource limits give each `virt-launcher` pod a memory limit. The KubeVirt user guide
(*Resources requests and limits*, v1.10) sets this limit to **twice the memory request** by
default. The namespace label `alpha.kubevirt.io/auto-memory-limits-ratio` changes the ratio.
A VM whose limit is set by hand is left alone.

With the default ratio, a VM uses twice its share of `limits.memory`. A 512 Mi flavor
(launcher request ≈ 777 Mi) takes 1.5 GiB of a 2 GiB quota. A user could run one small VM where
the quota promises two, and the 1 GiB flavor (≈ 1.3 GiB request, ≈ 2.5 GiB limit) would never
start. The launcher pod is refused asynchronously, after the VM was accepted.

Milestone M4 also has to fix what the API's pre-flight check counts for a new VM.

## Decision

- The controller labels every tenant namespace with
  `alpha.kubevirt.io/auto-memory-limits-ratio: "1"`. The memory limit of the launcher's `compute`
  container then equals its request, and a VM counts almost the same in `requests.memory` and
  `limits.memory`. Users cannot change namespace labels (R4).
- `POST /vms` checks the quota first: one pod, `requests.cpu` = vCPUs × 100m (KubeVirt's
  default CPU allocation ratio) + 5m, `requests.memory` = guest memory + 291 Mi + 8 Mi per vCPU,
  `limits.memory` = guest memory + 315 Mi + 8 Mi per vCPU, and one PVC of the root disk size plus
  6% (`requests.storage`): CDI enlarges a Filesystem PVC by its filesystem overhead.
  [0011](0011-quotas-and-clear-errors.md) measured 265 Mi for the `compute` container alone; the
  `guest-console-log` sidecar adds its own requests and limits. The VM count is **not** checked by the API: Kubernetes
  refuses the `VirtualMachine` synchronously (`count/virtualmachines.kubevirt.io`). Test T5
  covers both paths.
- The default storage quota is 12 GiB: the two VMs of the default quota take 10.6 GiB.
- `POST /vms` refuses with 409 a volume already used by a VM or a pod (`VOLUME_IN_USE`), and a name
  whose root disk `<vm>-root` already exists (`ALREADY_EXISTS`): CDI adopts an existing PVC of that
  name, and the VM would boot from it instead of the image.
- Each VM gets a fixed random MAC address at creation. KubeVirt otherwise generates one per start,
  while cloud-init pins Debian's netplan to the first: checked on the cluster, a Debian VM had no
  network after a restart.
- The overhead, the CPU per vCPU and the root disk size (default 5 GiB, at least the largest
  image's virtual size) are API configuration (`polyopenstack.vms.*`). The chart sets the root
  disk size and the StorageClass.

## Consequences

- The memory the quota promises is the memory VMs can use. Launcher memory is not overcommitted,
  which is what a cloud's flavors mean anyway.
- The label is applied by server-side apply with the other namespace labels, so it is restored
  if removed by hand, and existing tenants get it at their next reconciliation (≤ 10 min).
- The overhead is an estimate. If KubeVirt asks for more (larger guests, more devices), the
  launcher pod is still refused by Kubernetes, and the VM view shows it in its `problem` field.
- `problem` ignores the warnings CDI emits for normal clone steps (`UploadTargetInUse`,
  `Clone Complete`…) and the events of a previous start or of a deleted VM of the same name.

## Verification (2026-12-17, on the cluster)

| Flavor | `requests.memory` used | `limits.memory` used | `requests.cpu` used |
|--------|------------------------|----------------------|---------------------|
| small (1 vCPU, 512 Mi) | 810.4 Mi | 834.2 Mi | 105m |
| medium (1 vCPU, 1 Gi) | 1322.4 Mi | 1346.2 Mi | 105m |
| large (2 vCPU, 2 Gi) | 2354.4 Mi | 2378.2 Mi | 205m |

- With the label, the `compute` container has the same memory request and limit (777 Mi for small).
- A 5 Gi root disk counts 5690831668 bytes in `requests.storage`. The clone needs no temporary PVC
  in the tenant namespace. Two small VMs run within the default memory quota and 12 GiB of storage.

## Alternatives considered

- Leave the ratio at 2 and count twice the request in the pre-flight check. This keeps the quota
  honest but halves the usable VM memory on a node that has 3.6 GiB for all tenants.
- Set `limits.memory` on each VM by hand. The value must include KubeVirt's overhead, which only
  KubeVirt computes exactly, and an instancetype VM should not override its flavor's resources.
- Drop `limits.memory` from the quota. KubeVirt would then set no limit at all, and a VM could
  use more memory than its share (R6).
