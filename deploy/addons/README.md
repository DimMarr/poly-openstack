# Add-ons

Versions are pinned in `versions.env` and copied into the header of `install.sh` at release time.

| Add-on | Why | ADR |
|--------|-----|-----|
| local-path-provisioner | Default StorageClass, no Talos prerequisite | [0007](../../docs/adr/0007-storage-local-path.md) |
| KubeVirt | VMs, live migration | [0012](../../docs/adr/0012-vm-images-and-flavors.md) |
| CDI | Image import and cloning | [0012](../../docs/adr/0012-vm-images-and-flavors.md) |

The KubeVirt version matches the one already running on the course cluster (v1.10.0) so the
installation adopts it instead of upgrading it.
