# 0014. One-line installation: install.sh, pinned add-ons, OCI Helm chart, no Talos prerequisite

- Status: Accepted (amends ARCHITECTURE.md section 12)
- Date: 2026-12-14
- Requirements: R17

## Context

The subject requires installation with **one command on a bare cluster** ("son réseau de pods et
rien d'autre"), no manual action before or after, re-runnable without breaking or duplicating.
`curl … | sh` provides no local checkout: `helm install deploy/charts/polyopenstack` cannot work as
written in the initial spec. KubeVirt v1.10.0 was installed by hand on the current cluster and must
be adopted, not duplicated.

## Decision

```
curl -sfL https://raw.githubusercontent.com/DimMarr/poly-openstack/main/install.sh | sh
```

- `install.sh` is POSIX `sh`, needs `kubectl` + `helm`, and reads pinned versions from its own
  header (copied from `deploy/addons/versions.env` at release time). `POLYOPENSTACK_VERSION` selects
  the release (default: latest tag).
- Steps, all idempotent: checks (cluster-admin, Cilium present, KVM or emulation) → PodSecurity
  labels → local-path-provisioner → KubeVirt (operator manifest + CR, `useEmulation` set
  automatically if no node exposes `devices.kubevirt.io/kvm`) → CDI → catalog (raw URLs pinned to
  the release tag) → secrets created only if absent → `helm upgrade --install polyopenstack
  oci://ghcr.io/<owner>/charts/polyopenstack --version <tag>` → wait → print URL and admin password
  command.
- `kubectl apply --server-side` for manifests; secrets with `kubectl create --dry-run=client -o
  yaml | kubectl apply` guarded by an existence test so they are never regenerated.

## Consequences

The **Talos prerequisites list becomes empty** (only: nested virtualization, already present, and
open ports). Test T13 re-runs the script and checks no object changed except generations.

## Alternatives considered

- helmfile / Argo CD — one more tool to install before installing.
- Cloning the repository in the script — requires git on the machine and a public repository
  anyway; the OCI chart is versioned and smaller.
