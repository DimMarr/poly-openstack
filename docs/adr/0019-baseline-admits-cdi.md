# 0019. The tenant baseline policy admits the CDI namespaces

- Status: Accepted (amends the baseline of [0009](0009-network-isolation.md))
- Date: 2026-12-15
- Requirements: R5, R8, R11

## Context

The baseline `polyopenstack-baseline` of [0009](0009-network-isolation.md) admits ingress from the
tenant's own namespace only. CDI needs network paths into the tenant namespace:

- **host-assisted clone** (the only clone strategy with local-path, which has neither CSI clone
  nor snapshots, [0007](0007-storage-local-path.md)): the clone source pod runs in
  `polyopenstack-images` and pushes the disk to an upload server pod in the tenant namespace;
- **progress**: `cdi-deployment` (namespace `cdi`) reads the progress of importer pods running
  in the tenant namespace from their metrics endpoint; `cdi-uploadproxy` forwards uploads to
  upload servers in the tenant namespace.

Every VM creation clones a DataSource of the catalog ([0012](0012-vm-images-and-flavors.md)), so
the baseline as written would block it.

## Decision

The baseline also admits ingress from endpoints of the namespaces `polyopenstack-images` and
`cdi`, by namespace label in `matchLabels` (not scoped to the tenant namespace). Egress is
unchanged.

## Consequences

- Neither namespace runs tenant workloads: `polyopenstack-images` holds the catalog and CDI's
  temporary pods, `cdi` holds CDI itself; users have no write right in either. The cross-tenant
  deny of the tenant CCNP does not apply to them (no owner label), as before.
- A compromised CDI pod could reach tenant pods; CDI is trusted infrastructure anyway (it writes
  the tenants' disks).
- T8 (M4) must still clone through VMs' `dataVolumeTemplates`, i.e. as the tenant's `default`
  ServiceAccount ([0018](0018-image-clone-authorization.md)).

## Alternatives considered

- A per-clone policy written by the API — the clone is started by virt-controller from the VM's
  `dataVolumeTemplates`, after the API call returns; the API cannot know when it ends.
- Restricting to CDI pod labels and port 8443 — tighter, but couples the baseline to CDI's
  internal labels and ports, which change between releases.

## Verification (2026-12-15, M2)

Tenant `e2e-cdi` created by the controller, DataVolume cloning the `alpine-3-23` DataSource
(local-path, host-assisted clone):

| Baseline | Result |
|----------|--------|
| As decided (ingress from `polyopenstack-images` and `cdi`) | `Succeeded` in about 30 s |
| CDI rule removed (ingress from the namespace only) | stuck in `CloneInProgress` at 0.04 % after 3 min, source pod restarting |
