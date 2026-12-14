# 0003. Kubernetes is the source of truth; PostgreSQL holds technical data only

- Status: Accepted
- Date: 2026-12-14
- Requirements: R15, R16

## Context

Everything Poly-OpenStack manages must be a Kubernetes resource, re-read on every request. A database
is allowed for technical data only, must be deployed by the install line and survive restarts.

## Decision

- Business state lives in Kubernetes only: `PolyUser` (accounts, quota, role, suspension),
  namespaces, VMs, workloads, volumes, policies, Services.
- PostgreSQL (StatefulSet, PVC on the default StorageClass, [0007](0007-storage-local-path.md))
  holds `credentials` (Argon2id hash), `sessions` (JWT `jti`, revocation) and `audit_log`.
  Schema migrations by Flyway (`api/src/main/resources/db/migration`).
- No cache answers a `GET`: each read calls the Kubernetes API with the impersonated client.
- The database is never authoritative on existence: login requires the `PolyUser` to exist and
  not be suspended. Orphan credentials (account deleted with kubectl) are harmless and are purged
  by the API (on login attempt and by a periodic job), so the controller never calls the API.

## Consequences

The API can be killed or scaled to N replicas without losing anything (test T12). Creating a
`PolyUser` with kubectl yields an account without password: the admin sets it from the console.

## Alternatives considered

- Password hashes in Secrets, no database — possible, but sessions and a queryable audit log
  would be awkward.
- Controller calls the API to purge rows on deletion (initial spec) — couples the controller to
  the API's availability for no benefit.
