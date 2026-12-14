# Catalog

Applied by `install.sh` (step "catalog"), from the raw URLs of the release tag.

- `images/`: one `DataVolume` + `DataSource` per OS image in `polyopenstack-images`, pinned URL
  and `sha512` checksum. Each DataVolume carries
  `cdi.kubevirt.io/storage.bind.immediate.requested: "true"`: the default StorageClass is
  `WaitForFirstConsumer` and a golden image has no consumer
  ([ADR 0007](../../docs/adr/0007-storage-local-path.md)). DataSources offered to users are
  labelled `polyopenstack.polytech.fr/image=true` and annotated with a display name and the
  image's default SSH user. `install.sh` waits for the imports.

  | DataSource | Image | Virtual size |
  |------------|-------|--------------|
  | `debian-12` | Debian 12 genericcloud, build 20261130-2678 | 3 GiB |
  | `alpine-3-23` | Alpine 3.23.4 nocloud, BIOS, cloud-init | 200 MiB |

  The Alpine image is the BIOS variant: KubeVirt boots with SeaBIOS by default, and the 3.24+
  cloud images no longer publish an explicit BIOS build. DataVolume specs are immutable: to
  update an image, add a new pair with a new name.
- `flavors/`: `VirtualMachineClusterInstancetype` `polyopenstack-small|medium|large`, labelled
  `polyopenstack.polytech.fr/flavor=true`.

See [ADR 0012](../../docs/adr/0012-vm-images-and-flavors.md).
