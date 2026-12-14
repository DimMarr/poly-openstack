# Catalog

Applied by `install.sh` (step "catalog"), pinned to the release tag.

- `images/`: one `DataVolume` + `DataSource` per OS image in `polyopenstack-images`. Each
  DataVolume carries `cdi.kubevirt.io/storage.bind.immediate.requested: "true"`: the default
  StorageClass is `WaitForFirstConsumer` and a golden image has no consumer
  ([ADR 0007](../../docs/adr/0007-storage-local-path.md)).
- `flavors/`: `VirtualMachineClusterInstancetype` `polyopenstack-small|medium|large`, labelled
  `polyopenstack.polytech.fr/flavor=true`.

See [ADR 0012](../../docs/adr/0012-vm-images-and-flavors.md).
