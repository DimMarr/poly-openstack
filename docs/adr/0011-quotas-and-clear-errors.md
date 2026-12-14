# 0011. Quotas: synchronous pre-flight check and asynchronous failure reporting

- Status: Accepted
- Date: 2026-12-14
- Requirements: R3, R6, R10

## Context

The initial error mapping (ARCHITECTURE.md section 11.2) only covers **synchronous** quota
rejections. Most of them are asynchronous:

- a `VirtualMachine` is accepted, then virt-controller fails to create the `virt-launcher` pod
  (`exceeded quota: requests.memory`), visible only in VMI conditions and events;
- a `Deployment` is accepted, then its ReplicaSet fails to create pods (`ReplicaFailure`);
- CDI importer/clone pods also consume pod, CPU and memory quota in the user's namespace.

Also, the `virt-launcher` pod requests more than the guest memory (virtualization overhead), and a
`LimitRange` default limit lower than the requested memory makes the pod invalid.

## Decision

- **Pre-flight**: before creating a VM or workload, the API reads `ResourceQuota.status` (as the
  user) and computes the request (instancetype + estimated launcher overhead, or replicas ×
  resources). If it does not fit, it returns `409 QUOTA_EXCEEDED` with
  "Quota dépassé : <ressource> demandé <x>, utilisé <y>, limite <z>" — nothing is created.
- **Asynchronous failures** are surfaced: VM and workload DTOs carry a `problem` field built from
  conditions/events (`FailedCreate … exceeded quota`), displayed by the console.
- Quota keys: `requests.*` only for CPU and memory, plus `limits.memory`; KubeVirt's automatic
  resource limits (`AutoResourceLimitsGate`, GA in v1.10.0, always on) give launcher pods limits
  when the namespace quota has limits. The `LimitRange` only sets defaults for plain containers.
- CDI pod resource requirements are set small in the `CDI` CR and documented as counted in the
  user's quota.

## Consequences

The pre-flight is advisory (a race remains between two concurrent creations); Kubernetes stays the
enforcer. Test T5 covers both paths (VM count: synchronous; memory: pre-flight).

## Alternatives considered

- Relying on Kubernetes errors only — VMs would appear "created" then stay stuck, with no clear
  message (fails R3).

## Verification (2026-12-14, issues #3, #5)

- KubeVirt v1.10.0 source (`pkg/virt-config/featuregate`): `AutoResourceLimitsGate` is GA;
  `HotplugVolumes` is deprecated since v1.9 and replaced by `DeclarativeHotplugVolumes` (Beta,
  enabled by default), which also serves the `addvolume`/`removevolume` subresources; `Snapshot`
  is Beta (enabled). **The KubeVirt CR needs no feature gate.**
- Launcher overhead measured: a VM with 256 Mi of guest memory gets a `virt-launcher` pod
  requesting **521 Mi** memory and 100m CPU, i.e. about **265 Mi of overhead** per VM. The
  pre-flight check uses `guest memory + 265 Mi` until a finer formula is needed.
- CDI v1.67.0 imports and clones correctly with KubeVirt v1.10.0.
