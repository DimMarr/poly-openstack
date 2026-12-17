# 0023. Security groups apply live; an exposure owns the group that opens its port

- Status: Accepted (completes [0009](0009-network-isolation.md) and [0010](0010-workload-exposure-nodeport.md))
- Date: 2026-12-17
- Requirements: R5, R12, R15

## Context

A security group is a `CiliumNetworkPolicy` `sg-<name>` selecting the pods labelled `sg-<name>=true`
(ARCHITECTURE.md section 10.2). The spec attaches a group by adding that label to the template of the
VM or Deployment. That leaves three questions:

- **KubeVirt copies the labels of a VM's template to its pod only when the VM starts.** With the
  template alone, opening a port would need a restart.
- **Any change of a Deployment's template replaces its pods.** Opening a port together with an
  exposure would restart the application.
- **What happens to the group and the exposure when their target is deleted?** Names are reused: a
  Service or a label left behind would expose the next VM of that name without the user asking.

## Decision

**Attaching and detaching** (`POST /security-groups/{name}/attach|detach`). The response says what
happens (`effect`, and `message` in French):

| Target | Effect |
|--------|--------|
| Running VM | `LIVE`: the label is also set on the `VirtualMachineInstance` and on its `virt-launcher` pod, as the user |
| Single pod | `LIVE`: labels are mutable |
| Deployment | `ROLLOUT`: the template changes; the quota pre-flight counts the extra pod |
| Stopped VM, Deployment at 0 replicas | `NEXT_START` |

**Rules** are a port, a protocol (TCP or UDP) and a source: `world`, or `namespace` (already allowed by
the baseline). Changing them applies at once.

**Groups and names.** Giving an unknown group to a new VM or workload is refused, and so is deleting an
attached group (`409 SECURITY_GROUP_IN_USE`): a label without its group would silently open ports if a
group of that name were created later.

**Exposure with its group** (`openPort: true` on `POST /exposures`). The group is named like the
exposure and selects `workload=<target>` instead of a `sg-*` label. Nothing is restarted, not even a
Deployment. It belongs to the exposure: it cannot be attached elsewhere or deleted alone, and it is
deleted with the exposure. If it cannot be created, the Service is deleted too. Without `openPort`, the
exposure says whether its port is `open`.

**Ownership.** The Service has an `ownerReference` to its VM or Deployment, and the group one to the
Service: Kubernetes deletes them in cascade, also when the target is deleted with kubectl. A single pod
owns nothing, because changing it recreates it ([0022](0022-volumes-and-attachment.md)):
`DELETE /workloads` deletes its exposures.

**Policies written with kubectl.** Every `sg-*` policy is listed. If it says more than the rules can
show, it is marked `custom` and the API does not change its rules. Other policies, the baseline
included, cannot be reached through `/security-groups`. A protected policy is refused to admins by the
API, as the ValidatingAdmissionPolicy only applies to users.

## Consequences

- Opening a port of a VM, or of anything with its exposure, never interrupts it.
- Deleting a VM or workload frees its node ports. A new exposure gets another port.
- A single pod deleted with kubectl leaves its exposure, shown without target. It counts in the quota
  until it is deleted.
- A VM or workload made with kubectl can only be exposed if its pods have the label
  `workload=<name>`: the API refuses with a message that names the label.
- Isolation between tenants does not depend on any of this: the deny policy of
  [0009](0009-network-isolation.md) wins over every group.

## Alternatives considered

- Template label only — a VM restart to open a port.
- `openPort` through a `sg-*` label — restarts the pods of a Deployment, and needs quota for one more.
- Exposures kept when their target is deleted, like an OpenStack floating IP — here the address is
  only a port of the node, so there is nothing worth keeping, and the next target of that name would be
  exposed.

## Verification (2026-12-17, on the cluster)

T6 and T7 pass with the API of this change run outside the cluster against it: group attached to and
detached from a running VM with the same VMI and no `RestartRequired` condition, SSH from outside
through the NodePort, bob blocked on the node port and on the VM's address, a Deployment exposed and
opened with the same pod, exposures deleted with their target.
