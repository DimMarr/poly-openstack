# 0018. Image cloning is authorized for each tenant's default ServiceAccount

- Status: Accepted (amends ARCHITECTURE.md section 9.2)
- Date: 2026-12-14
- Requirements: R8

## Context

The spec granted `datavolumes/source` (create) in `polyopenstack-images` to the group
`polyopenstack:users`, assuming the clone is authorized as the user who creates the VM.
`tests/spikes/m0-vm-local-path.sh` showed otherwise: the VM stayed `Stopped` with the event

```
UnauthorizedDataVolumeCreate: Not authorized to create DataVolume vm1-root: User
system:serviceaccount:spike-vm:default has insufficient permissions in clone source namespace spike-images
```

virt-controller creates the DataVolumes of `dataVolumeTemplates` and checks the clone permission
of the **ServiceAccount `default` of the VM's namespace**, not of the user.

## Decision

- The chart creates a Role `polyopenstack-image-clone` in `polyopenstack-images`
  (`cdi.kubevirt.io/datavolumes/source: create`).
- The controller creates, for each tenant, a RoleBinding `polyopenstack-image-clone-<name>` in
  `polyopenstack-images` to `ServiceAccount default` of `user-<name>`, owned by the PolyUser and
  removed with it (reconciliation step after the namespace).
- The group `polyopenstack:users` keeps read access to `datasources` (listing images, kubectl
  parity) and `datavolumes/source` (users cloning by hand with kubectl).

## Consequences

Cloning works for console and kubectl users alike. Any pod running as `default` in a tenant
namespace can clone catalog images, which only exposes public OS images. Test T8 covers it.

## Alternatives considered

- Binding the group `system:serviceaccounts` — every ServiceAccount of the cluster could clone;
  broader than needed.
- Copying images into each tenant namespace — multiplies disk usage on a 34 GB node.
