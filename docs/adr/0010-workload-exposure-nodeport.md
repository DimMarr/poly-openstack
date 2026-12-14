# 0010. "Floating IP" is a NodePort Service

- Status: Accepted
- Date: 2026-12-14
- Requirements: R12

## Context

The cluster has one node IP (162.38.112.223) and no free address range, so no `LoadBalancer`
(Cilium LB-IPAM is enabled but has no pool).

## Decision

Exposing a workload creates a `Service type: NodePort` selecting
`polyopenstack.polytech.fr/workload=<name>`, port allocated by Kubernetes, counted by the
`services.nodeports` quota. The console shows `<node IP>:<nodePort>` and offers to create the
matching security group (the port must also be opened to `world`). `externalTrafficPolicy:
Cluster` (single node: source IP is preserved anyway).

## Consequences

Same function as a floating IP (reachable from outside), different address shape. Documented in
the README. If an IP becomes available: LB-IPAM pool with a shared IP
(`lbipam.cilium.io/sharing-key`) behind the same API.

## Alternatives considered

- `LoadBalancer` — impossible without IPs.
- `hostPort` — forbidden by PodSecurity `baseline` and not quota-countable.
