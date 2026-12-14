# 0007. Storage: local-path-provisioner instead of Longhorn

- Status: Accepted (supersedes the Longhorn choice of ARCHITECTURE.md v0)
- Date: 2026-12-14
- Requirements: R11, R15 (PostgreSQL persistence), R17

## Context

Checked on the cluster on 2026-12-14 (`kubectl get sc,csidrivers`, `talosctl get extensions`,
`talosctl get disks`, kubelet stats summary):

- no StorageClass and no CSI driver;
- Talos extensions: `intel-ucode`, `qemu-guest-agent` only — **no `iscsi-tools`**, which Longhorn
  requires; adding it means changing the Talos image (forbidden: the subject requires a bare
  cluster and no manual action before installation; project rule 7);
- a single node with one 34 GB disk (about 25 GiB free on `/var`) and 6 vCPU / 7.4 GiB RAM.

### Can Longhorn be installed anyway?

Technically yes, but **not by the install line**. Longhorn v1 attaches every volume through iSCSI
and runs `iscsiadm` on the host; Talos only provides it through the `siderolabs/iscsi-tools`
extension. Getting it means building a new Talos image (Image Factory schematic with
`iscsi-tools` + `util-linux-tools`), running `talosctl upgrade` on the node, and patching the
machine config (`kubelet.extraMounts` for `/var/lib/longhorn`). Longhorn v2 (SPDK) needs hugepages
and kernel modules: also a Talos change. This is a manual action **before** installation, which
the subject forbids ("cluster nu", "aucune action manuelle avant"), and the evaluated cluster would
not have it. On top of that:

- what Longhorn would bring here is moot: replication needs several nodes, and RWX "migratable"
  volumes only matter for live migration, impossible on one node ([0015](0015-single-node-cluster.md));
- it costs about 1 GiB of RAM (manager, driver, instance managers, UI) out of ~3.9 GiB free.

Longhorn is therefore rejected for this cluster.

## Decision

We install **rancher/local-path-provisioner** (pinned, `deploy/addons/versions.env`) with a
`local-path` StorageClass (`WaitForFirstConsumer`, `reclaimPolicy: Delete`) marked default, data
under `/var/local-path-provisioner` (writable on Talos). VM disks use `volumeMode: Filesystem`
(KubeVirt `disk.img`), containers and PostgreSQL use the same class.
The StorageClass names used by Poly-OpenStack are chart values (`storage.vmClass`,
`storage.containerClass`) so a shared storage can be plugged in later without code changes.

## Consequences

- Zero Talos prerequisite for storage; very low memory footprint.
- **RWO only**: VMs with persistent disks would not be live-migratable on a multi-node cluster
  either; irrelevant here ([0015](0015-single-node-cluster.md)). No CSI snapshots (bonus out of
  reach with this class).
- No thin cloning: every VM copies its image (host-assisted CDI clone). With ~25 GiB free, the
  catalog uses small images and flavors cap disk size ([0012](0012-vm-images-and-flavors.md)).
- Golden images in the catalog namespace have no consumer: their DataVolumes carry
  `cdi.kubevirt.io/storage.bind.immediate.requested: "true"`, otherwise they wait forever for a
  first consumer.

## Alternatives considered

- Longhorn — requires `iscsi-tools` + `util-linux-tools` extensions and `extraMounts`, i.e. a Talos
  change; heavy; replication useless on one node.
- Rook-Ceph — needs a dedicated disk; far too heavy.
- In-cluster NFS provisioner (RWX, migratable) — useful only with several nodes.

## Verification (2026-12-14, issue #3)

- The upstream manifest stores data under `/opt/local-path-provisioner`; `install.sh` rewrites it
  to `/var/local-path-provisioner`. Both work on Talos **without** `kubelet.extraMounts`.
- `tests/spikes/m0-local-path.sh`: data written in a PVC survives the pod's recreation.
- `tests/spikes/m0-vm-local-path.sh`: a CDI import (27 s for CirrOS) and a cross-namespace clone
  + VM boot (67 s) work on `local-path` in Filesystem mode; the VMI reports
  `LiveMigratable: False`, as expected with RWO disks.
