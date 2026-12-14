# 0006. kubectl credentials are x509 client certificates issued through the CSR API

- Status: Accepted
- Date: 2026-12-14
- Requirements: R2

## Context

Each user downloads a kubeconfig in their own name. No identity provider is available.
Checked on the cluster: kube-controller-manager runs with `--controllers=*` and
`--cluster-signing-cert-file/--cluster-signing-key-file`, so the
`kubernetes.io/kube-apiserver-client` signer is active (a real CSR round-trip remains to be tested).

## Decision

The controller generates an ECDSA P-256 key, creates a `CertificateSigningRequest`
(`kubernetes.io/kube-apiserver-client`, `client auth`, `expirationSeconds` = 90 days), approves
it, builds the kubeconfig (server = `polyopenstack.kube.public-url`, namespace `user-<name>`) and
stores it in Secret `polyopenstack-kubeconfig`. It renews when less than 30 days remain.

The controller approves **only** CSRs it created (label + name it chose) whose subject is exactly
`CN=polyopenstack:<name>` and `O=polyopenstack:users` (or `polyopenstack:admins`), for an existing `PolyUser`.

## Consequences

- Certificates cannot be revoked. Suspension removes the RoleBinding, but a suspended user keeps
  the rights bound to the **group** `polyopenstack:users` (read instancetypes, image catalog).
  Acceptable: read-only, non-sensitive.
- **Name reuse is dangerous**: deleting `alice` and recreating `alice` would give back access to
  the old certificate holder. The API refuses to create an account whose name was deleted less
  than 90 days ago (tombstone in `credentials` with `deleted_at`), hence the shorter 90-day
  lifetime instead of one year.

## Alternatives considered

- OIDC (Dex/Keycloak) — revocable, but one more component and memory we do not have; bonus only.
- ServiceAccount tokens per user — identity would be `system:serviceaccount:...`, not the user.

## Verification (2026-12-14, issue #1)

`tests/spikes/m0-csr.sh`: a CSR for `CN=polyopenstack:spike-csr-user, O=polyopenstack:users` with
`expirationSeconds: 7776000` was approved and signed by `O=kubernetes`; the certificate is valid
exactly 90 days (the requested lifetime is honoured), `kubectl auth whoami` reports the user and
group `polyopenstack:users`, and the identity has no right without a binding.
