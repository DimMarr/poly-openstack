# 0015. Single-node cluster: live migration is implemented but cannot be demonstrated

- Status: Accepted
- Date: 2026-12-14
- Requirements: R13, R16

## Context

`kubectl get nodes` on 2026-12-14: one node, `dungbomb-1`, control-plane without taint, 6 vCPU,
7.4 GiB allocatable memory (about 3.9 GiB available with only KubeVirt running), 34 GB disk.
The node is a VM with nested virtualization (`vmx`, `devices.kubevirt.io/kvm` allocatable).
**No additional machine is available**: the single node is a permanent constraint of the project.

KubeVirt only migrates a VMI to **another** node, so "migration à chaud en un clic" (R13) cannot
succeed on this cluster, whatever the code does.

## Decision

1. Implement the feature fully: admin button → `VirtualMachineInstanceMigration`. Before
   creating it, the API checks that the VMI is `LiveMigratable` and that another schedulable node
   exists; otherwise it returns a clear message ("Migration impossible : aucun autre nœud
   disponible") instead of a migration stuck in `Pending`.
2. The code stays multi-node correct (no assumption of one node), so the feature works on any
   cluster with two nodes and shared or migratable storage.
3. The README and the demonstration explain the limit; test T11 asserts the clear refusal on a
   single-node cluster and the actual migration when two nodes exist.
4. Size everything for one node: API ×2 (R16), controller ×1, console ×1, PostgreSQL ×1, JVM
   heaps capped; no pod anti-affinity that would leave replicas `Pending` (as already happens to
   `cilium-operator`).

## Consequences

R13 is covered by code, tests and explanation, not by a live demonstration. Storage choices no
longer need to serve live migration ([0007](0007-storage-local-path.md)).

## Alternatives considered

- Adding a node — no machine available.
- A second Talos node as a nested VM on the same host — no capacity (3.9 GiB free) and not a
  real failure domain.
