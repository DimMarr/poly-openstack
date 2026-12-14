# 0004. Kubernetes enforces authorization through impersonation

- Status: Accepted
- Date: 2026-12-14
- Requirements: R2, R4, R7

## Context

Rights must be enforced by Kubernetes: a forged request against another user's namespace must be
refused by Kubernetes itself, and the downloaded kubeconfig must grant exactly the console's rights.

## Decision

Every Kubernetes call made for a user uses a per-request client with
`Impersonate-User: polyopenstack:<name>` and `Impersonate-Group: polyopenstack:users|polyopenstack:admins`.
The `polyopenstack-api` ServiceAccount itself only has: `impersonate` on users and on the two groups
(`resourceNames`), `get/list/create` on `polyusers` (bootstrap admin), `get` on its own Secrets,
and cluster-wide `list/watch` of the kinds streamed in real time ([0013](0013-real-time-events.md)).

The only application-side check allowed: the impersonated name is the JWT `sub`, after checking
that the `PolyUser` exists, is not suspended and has the role carried by the group.
Admins are impersonated too (group `polyopenstack:admins` bound to ClusterRole `polyopenstack-admin`).

## Consequences

A bug in the API cannot grant more than RBAC allows. The ServiceAccount's `impersonate` right is
the most sensitive credential of the system: it is never mounted anywhere else.
Kubernetes cannot restrict impersonation by prefix, hence the application-side check above,
covered by unit tests and by e2e test T3.

## Alternatives considered

- Authorization checks inside the API with a privileged ServiceAccount — violates R4.
- Calling Kubernetes with the user's own certificate — the API would have to store private keys.
