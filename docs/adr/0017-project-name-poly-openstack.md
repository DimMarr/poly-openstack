# 0017. The project is named Poly-OpenStack

- Status: Accepted
- Date: 2026-12-14

## Context

The subject calls the project "PolyCloud". The team prefers a name that states the goal, an
OpenStack-like service built at Polytech. The repository had a single commit, so renaming every
technical identifier was cheap.

## Decision

- Display name: **Poly-OpenStack**. Repository: `DimMarr/poly-openstack`.
- Technical identifier: **`polyopenstack`** everywhere: Java packages `fr.polytech.polyopenstack`,
  Maven artifacts, CRD group `polyopenstack.polytech.fr`, namespaces `polyopenstack-system` and
  `polyopenstack-images`, Kubernetes users and groups `polyopenstack:<name>`,
  `polyopenstack:users|admins`, labels, images `ghcr.io/dimmarr/polyopenstack-*`, Helm chart,
  environment variables `POLYOPENSTACK_*`.
- The `PolyUser` kind and the `user-<name>` namespaces keep their names.
- The official subject keeps its file name (`docs/2026-do4-kubevirt-projet-polycloud.pdf`).

Earlier ADRs were updated mechanically for the new identifiers; their decisions are unchanged.

## Consequences

One name everywhere, no "polycloud" left in the code. "OpenStack" is a trademark of the OpenInfra
Foundation: the README states that the project is a student project, not affiliated with it.
