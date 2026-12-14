# 0009. Tenant isolation by a cluster-wide deny policy plus a namespace baseline

- Status: Accepted (amends ARCHITECTURE.md section 10.1)
- Date: 2026-12-14
- Requirements: R5, R12

## Context

Users get write access to `CiliumNetworkPolicy` in their namespace (security groups, and kubectl
parity with the console). The initial design protected one namespaced baseline policy with a
ValidatingAdmissionPolicy. But Cilium policies are additive: a user can always write a *new*
allow policy (e.g. egress to `cluster`, `host`, `kube-apiserver`). Cross-tenant traffic still
needs both sides to allow it, yet the isolation then depends on every tenant's policies.

Separately, a user able to create Services can set `spec.externalIPs` and intercept traffic
(CVE-2020-8554); nothing in the initial design forbade it.

## Decision

For each tenant the controller writes:

1. A **CiliumClusterwideNetworkPolicy** `polyopenstack-tenant-<name>` (cluster-scoped, users have no
   right on it) selecting the endpoints of `user-<name>`, with `ingressDeny` and `egressDeny`
   towards any endpoint whose namespace carries `polyopenstack.polytech.fr/owner` and is not
   `user-<name>`, and `egressDeny` to `host`/`remote-node` (node services). Deny rules win over
   any allow rule a user may write.
2. The namespaced **baseline** `polyopenstack-baseline` (default deny; allow intra-namespace,
   kube-dns, and egress to `world`), still protected by a ValidatingAdmissionPolicy for comfort.

Security groups remain namespaced CNPs `sg-<name>` matched by pod labels
(ARCHITECTURE.md section 10.2).

A ValidatingAdmissionPolicy bound to group `polyopenstack:users` also refuses Services with
`externalIPs`, `type: LoadBalancer` (also quota 0) or `ExternalName`.

## Consequences

Isolation no longer depends on what tenants write in their namespace. Users still freely open
their own ports. Tests T4, T6 and T7 must also include "alice writes an allow-all CNP, bob still
cannot reach her pods, she still cannot reach bob's".
Verified on the cluster, see below.

## Alternatives considered

- Namespaced baseline + VAP only (initial spec) — bypassable by additive allow policies.
- Standard `NetworkPolicy` — no deny rules, no `world` entity.

## Verification (2026-12-14, issue #4)

`tests/spikes/m0-cilium.sh`, two tenants with the policies above:

| Check | Result |
|-------|--------|
| alice → alice / alice → bob / bob → alice | allowed / blocked / blocked |
| Same, after **both** tenants write allow-all CNPs (`fromEntities/toEntities: [all]`) | allowed / blocked / blocked |
| alice → node (Talos apid tcp/50000), with allow-all | blocked (`egressDeny` host) |
| alice → Internet | allowed |
| Outside → alice's NodePort, no security group | blocked |
| Outside → alice's NodePort, port opened to `world` | allowed: external NodePort traffic is `world` |
| bob → alice's NodePort through the node IP | blocked (socket LB translates to alice's pod, deny applies) |
| alice → her own NodePort through the node IP | allowed |

The selector `k8s:io.cilium.k8s.namespace.labels.polyopenstack.polytech.fr/owner` with
`Exists`, combined with `k8s:io.kubernetes.pod.namespace NotIn [<own namespace>]`, works in deny
rules.
