# 0013. Real time: watch signals over WebSocket, data re-read through REST

- Status: Accepted
- Date: 2026-12-14
- Requirements: R14, R15, R16

## Context

The console must show state, address and node of every VM and pod in real time, while every data
read stays impersonated and uncached.

## Decision

Each API replica watches (ServiceAccount) pods, VMs, VMIs, deployments, PVCs, services,
datavolumes, migrations and nodes, and pushes a minimal signal `{kind, namespace, name, eventType}`
on `/ws/events` only to sessions allowed to see that namespace (all for admins). The console
invalidates the matching TanStack Query key and re-reads through REST with the user's identity.

## Consequences

No business data travels on the non-impersonated channel. Any replica can serve any session
(stateless). Watches hold an in-memory stream, not a cache used to answer requests.

## Alternatives considered

- Server-sent snapshots of objects — leaks data outside RBAC and duplicates state.
- Polling — simple but heavier and slower.
