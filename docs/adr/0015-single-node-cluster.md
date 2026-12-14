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

## Budget measured (2026-12-14, issue #6)

Kubelet stats summary after installing local-path-provisioner, KubeVirt and CDI:

| Namespace | Working set |
|-----------|-------------|
| kube-system (Cilium, CoreDNS, control plane) | 1233 MiB |
| kubevirt | 984 MiB |
| cdi | 140 MiB |
| local-path-storage | 11 MiB |
| **Node available** | **≈ 4.3 GiB** after removing the hand-made `testvm` (#7); disk 23.8 GiB free |

Remaining Poly-OpenStack components are estimated at about 0.7 GiB (API ×2 and controller as JVMs
of ~200 MiB each, PostgreSQL ~60 MiB, Nginx ~10 MiB), to be re-measured at the first full
installation (test T13). That leaves about **3.6 GiB for all tenants' workloads**: with
265 MiB of launcher overhead ([0011](0011-quotas-and-clear-errors.md)), about four
`polyopenstack-small` VMs in total. Default quotas are sized accordingly
(`deploy/charts/polyopenstack/values.yaml`), and the admin view must show the sum of
granted quotas against capacity so the admin can avoid over-committing (R6).

## Consequences

R13 is covered by code, tests and explanation, not by a live demonstration. Storage choices no
longer need to serve live migration ([0007](0007-storage-local-path.md)).

## Alternatives considered

- Adding a node — no machine available.
- A second Talos node as a nested VM on the same host — no capacity (3.9 GiB free) and not a
  real failure domain.
