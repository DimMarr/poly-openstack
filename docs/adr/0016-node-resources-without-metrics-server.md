# 0016. Admin node view uses allocatable vs requested, not live usage

- Status: Accepted
- Date: 2026-12-14
- Requirements: R13

## Context

`kubectl top node` fails: there is no metrics-server. On Talos, metrics-server needs kubelet
serving certificates (`rotate-server-certificates` + an approver), i.e. a Talos config change.

## Decision

The admin view shows, per node: capacity, allocatable, sum of pod requests/limits (computed from
the pod list), the pods and VMIs it runs. Live CPU/memory usage is out of scope; if needed later,
the kubelet `stats/summary` endpoint (proxied by the API server, admin only) is the fallback.

## Consequences

No extra component. What the scheduler uses (requests) is exactly what is shown, which is also
what quotas reason about.
