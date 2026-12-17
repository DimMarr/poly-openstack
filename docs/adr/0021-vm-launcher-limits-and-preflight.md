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
  `alpha.kubevirt.io/auto-memory-limits-ratio: "1"`. A launcher's memory limit then equals its
  request, and a VM counts the same in `requests.memory` and `limits.memory`. Users cannot change
  namespace labels (R4).
- `POST /vms` checks the quota first: one pod, `requests.cpu` = vCPUs × 100m (KubeVirt's
  default CPU allocation ratio), `requests.memory` and `limits.memory` = guest memory +
  265 Mi of launcher overhead (measured, [0011](0011-quotas-and-clear-errors.md)), and one PVC of
  the root disk size (`requests.storage`). The VM count is **not** checked by the API: Kubernetes
  refuses the `VirtualMachine` synchronously (`count/virtualmachines.kubevirt.io`). Test T5
  covers both paths.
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
- Not yet checked on the cluster (no cluster access while writing M4). T5 and T8 check it. The
  launcher's limit can also be read with
  `kubectl get pod -l kubevirt.io=virt-launcher -o jsonpath='{..resources}'`.

## Alternatives considered

- Leave the ratio at 2 and count twice the request in the pre-flight check. This keeps the quota
  honest but halves the usable VM memory on a node that has 3.6 GiB for all tenants.
- Set `limits.memory` on each VM by hand. The value must include KubeVirt's overhead, which only
  KubeVirt computes exactly, and an instancetype VM should not override its flavor's resources.
- Drop `limits.memory` from the quota. KubeVirt would then set no limit at all, and a VM could
  use more memory than its share (R6).
