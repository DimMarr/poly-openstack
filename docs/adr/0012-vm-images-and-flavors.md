# 0012. VM images through CDI DataSources; flavors are labelled cluster instancetypes

- Status: Accepted
- Date: 2026-12-14
- Requirements: R8, R10

## Context

KubeVirt v1.10.0 already deploys 65 common `VirtualMachineClusterInstancetype`s
(`cx1.*`, `u1.*`…). Disk space is about 25 GiB and there is no thin cloning
([0007](0007-storage-local-path.md)).

## Decision

- **Images**: namespace `polyopenstack-images`, one `DataVolume` (HTTP import, pinned URL and
  checksum) + one `DataSource` per image. Two small cloud images: **Debian 12 genericcloud**
  (~2 GiB virtual) and **Alpine (nocloud, cloud-init)** (<1 GiB). Ubuntu 24.04 minimal is an
  optional third entry. VMs clone the `DataSource` through `dataVolumeTemplates`.
- **Flavors**: our own `VirtualMachineClusterInstancetype`s `polyopenstack-small|medium|large`
  labelled `polyopenstack.polytech.fr/flavor=true`; the API lists only labelled ones, the admin
  manages them from the console. Sizes fit the node: small 1 vCPU/512 MiB, medium 1 vCPU/1 GiB,
  large 2 vCPU/2 GiB; root disk 5 GiB.
- Network: pod network, `masquerade`; SSH key via `cloudInitNoCloud`.
- Golden DataVolumes are bound immediately (see [0007](0007-storage-local-path.md)); cloning
  rights are granted as described in [0018](0018-image-clone-authorization.md).

## Consequences

Usable capacity on the current node: a handful of VMs. The README states it. Image import
progress (bonus) is read from `DataVolume.status.progress`.

## Alternatives considered

- `containerDisk` root disks — no persistence (but live-migratable without shared storage; see
  [0015](0015-single-node-cluster.md)).
- Listing all common instancetypes — too many, several do not fit the node.

## Implementation note (2026-12-14, issue #17)

Pinned images: Debian 12 genericcloud build 20261130-2678 has a **3 GiB** virtual size (not
~2 GiB), Alpine 3.23.4 nocloud BIOS 200 MiB; details in `deploy/catalog/README.md`. The decision
is unchanged.
