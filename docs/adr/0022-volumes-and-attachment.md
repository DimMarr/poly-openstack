# 0022. Volumes are blank DataVolumes; how they attach to VMs and containers

- Status: Accepted
- Date: 2026-12-17
- Requirements: R3, R9, R11, R15

## Context

A volume must attach to a running VM without a restart (hotplug), and to a container
(ARCHITECTURE.md section 11.5). The spec made it a plain `local-path` PVC.

- **KubeVirt does not hotplug an empty PVC.** A VM disk on a Filesystem PVC is the file `disk.img`.
  KubeVirt creates it when the VM starts, but not for a hotplugged volume: virt-handler bind-mounts
  an existing `disk.img` (`pkg/virt-handler/hotplug-disk/mount.go`, v1.10.0). With a plain PVC the
  attachment never completes: `HotplugFailed … disk.img: no such file or directory`, seen on the
  cluster.
- **ReadWriteOnce does not protect the data on one node**: two pods of the same node can write to
  the same volume.
- **A pod's volumes, environment and resources are immutable.**

## Decision

**Creation.** `POST /volumes` creates a CDI `DataVolume` with a `blank` source and the same name. CDI
creates the PVC and writes an empty `disk.img` in it. The DataVolume uses `spec.pvc`, so the PVC has
exactly the size asked, and requests immediate binding, so the volume is ready without waiting for a
consumer. The quota pre-flight counts the size and CDI's importer pod (100m, 64Mi, limit 512Mi). PVCs
made with kubectl are listed as well.

**One consumer at a time.** Attaching a volume used by a VM (even stopped), a Deployment (even at 0
replicas) or a pod is refused with `409 VOLUME_IN_USE`, and so is deleting it. The replicas of one
Deployment share it.

**Attaching and detaching.** The response says what happens (`effect`, and `message` in French):

| Target | Effect |
|--------|--------|
| Running VM, volume made by the API | `HOTPLUG`: `addvolume` / `removevolume`, no restart. KubeVirt's attachment pod (10m, 2M, limit 80M) is counted by the pre-flight |
| Stopped VM | `NEXT_START` |
| Deployment | `ROLLOUT`: the template changes and the pods are replaced |
| Single pod | `RECREATED`: deleted, then created again with the same name and spec |

- A plain PVC, or a disk given when the VM was created, is not hotpluggable: it only changes while
  the VM is stopped (`409 INVALID_STATE` otherwise).
- A Deployment with a volume uses the `Recreate` strategy, so that two generations of pods never
  write to the same files. Without a volume it is a rolling update with one extra pod, which the
  pre-flight of `PATCH /workloads` counts.
- Containers mount the subdirectory `data` of a prepared volume (`subPath`), so they do not see
  `disk.img`. PostgreSQL, for one, refuses a data directory that is not empty. A plain PVC is mounted
  at its root.

**Names.** VMs, Deployments and single pods share one set of names in a namespace: the Services that
expose them select `workload=<name>`. The API refuses a name already taken by another kind.

## Consequences

- A volume is usable about 10 s after its creation (`status: Preparing`).
- Creating a volume needs 512Mi of `limits.memory` free for a few seconds, even for a volume only
  used by containers. The refusal is a clear quota message.
- The content seen by a VM (the disk image) and by a container (`data/`) are separate: moving a
  volume from one to the other keeps both, but does not share files.
- Updating a Deployment that has a volume interrupts it for a few seconds.
- If the API stops between the deletion and the creation of a single pod, the pod is lost. Single
  pods have no controller by definition; a Deployment does not have this risk.
- On several nodes, immediate binding picks the volume's node before its consumer is known. With one
  node this does not matter ([0015](0015-single-node-cluster.md)); a shared storage class would not
  have the problem.

## Alternatives considered

- Plain PVC, attached only to stopped VMs — no hotplug, which the spec asks for.
- Plain PVC, with a pod run by the API to create `disk.img` when attaching — an imperative two-step
  operation that a crash leaves half done; CDI already does it as a controller.
- `WaitForFirstConsumer` instead of immediate binding — the first hotplug would also have to wait for
  CDI to fill the volume.
- Rolling update with a volume — two pods on the same files during each update.

## Verification (2026-12-17, on the cluster)

- Blank 1Gi DataVolume: ready in 9 s, PVC of exactly 1Gi. Hotplugged into a running Alpine VM as
  `/dev/vdc`, written by the guest, kept across a stop and start, detached without a restart (T10).
- Plain PVC on a running VM: stuck as described above. On a stopped VM: attached, and the VM starts.
- T9 and T10 pass with the API of this change run outside the cluster against it.
