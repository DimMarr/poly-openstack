# 0020. API errors in French with stable codes; sessions checked on every request

- Status: Accepted
- Date: 2026-12-17
- Requirements: R3, R4, R15, R16

## Context

Milestone M3 (API core) left four points open in the spec:

- the language of the messages returned to the console (spec section 16, issue #63);
- how the console tells a refusal made by Kubernetes from one made by the API (test T3);
- what `?namespace=` does for a non-admin (spec section 11.4 only mentions admins);
- how a session is invalidated (logout, suspension, role change, deletion) with a JWT that
  stays cryptographically valid for 8 hours, on several replicas, without a cache (R15, R16).

## Decision

**Errors.** Every error has the form `{code, message, details}`. `code` is stable and
machine-readable (`QUOTA_EXCEEDED`, `FORBIDDEN`, `NOT_FOUND`, `ALREADY_EXISTS`, `CONFLICT`,
`INVALID`, `UNAUTHENTICATED`, `INVALID_CREDENTIALS`, `ACCOUNT_SUSPENDED`, `TOO_MANY_ATTEMPTS`,
`NAME_RECENTLY_DELETED`, `SELF_LOCKOUT`, `NAMESPACE_REQUIRED`, `NO_QUOTA`,
`KUBECONFIG_NOT_READY`, `KUBERNETES_UNAVAILABLE`, `KUBERNETES_ERROR`). `message` is written in
**French**, for the students who use the console, and shown as is. When Kubernetes refused,
`details.source` is `kubernetes` and `details.kubernetesMessage` carries its message; a quota
overrun also lists `details.resources[]` (`resource`, `label`, `requested`, `used`, `limit`), with
`source` `kubernetes` (synchronous refusal) or `preflight` (ADR 0011). Code, logs and API
documentation stay in English.

**Namespace.** `?namespace=` is passed to Kubernetes for every account. The API does not check
it: for a user, Kubernetes answers 403 outside their namespace, which is exactly what T3 shows.
This keeps the rule of ADR 0004 (the only application-side check is the impersonated identity).

**Sessions.** The JWT (cookie `polyopenstack_session`, HttpOnly, Secure, SameSite=Strict, 8 h)
only proves who logged in. On every request the API also requires that its `jti` is an active
row of `sessions`, and that the `PolyUser` exists, is not suspended or being deleted, and still has
the role of the token. The role used for authorization is the PolyUser's. Logout revokes the
`jti`; a password change, suspension or role change by the admin revokes every session of the
account. Failed logins are recorded in `audit_log`; five within 15 minutes block the account's
logins (429), the same for all replicas.

## Consequences

- The console can translate messages later from `code` without changing the API.
- One PostgreSQL query and one Kubernetes `get` per request: acceptable for a course cluster, and
  what R15 asks (no cache).
- A login blocked by rate limiting can be used to lock an account out for 15 minutes; acceptable
  here, documented.
- Tests: `KubernetesErrorsTest`, `ApiTest` (Java); `tests/e2e/t3.sh`, `api-accounts.sh`.

## Alternatives considered

- English messages — the users and the spec's examples are French.
- Ignoring `?namespace=` for non-admins — hides the Kubernetes refusal T3 must show, and adds an
  application-side authorization rule.
- Short-lived JWT without a sessions table — no immediate logout or suspension.
- In-memory rate limiting — per replica, so twice as permissive with two replicas.
