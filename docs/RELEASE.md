# Release procedure

A release is a Git tag `vX.Y.Z`. Pushing it makes the CI (`.github/workflows/ci.yml`) publish one
coherent set ([ADR 0014](adr/0014-one-line-installation.md)):

| Artifact | Reference |
|----------|-----------|
| Images | `ghcr.io/dimmarr/polyopenstack-{api,operator,console}:X.Y.Z` (and `latest`) |
| Helm chart | `oci://ghcr.io/dimmarr/charts/polyopenstack`, version `X.Y.Z`, appVersion `X.Y.Z` |
| Catalog manifests | `deploy/catalog/` read by `install.sh` from the raw URLs of the tag |
| GitHub release | `vX.Y.Z`, created last, once everything above is published |

`install.sh` installs the latest GitHub release by default (`POLYOPENSTACK_VERSION` overrides it),
so a release only becomes the default once all its artifacts exist.

## Steps

1. On `main`, CI green. If an add-on version changed, `deploy/addons/versions.env` and the
   header of `install.sh` are identical (the CI checks it with `deploy/addons/check-versions.sh`).
2. If `model/` changed, the chart's CRD is up to date (the CI fails otherwise): copy
   `operator/target/kubernetes/polyusers.polyopenstack.polytech.fr-v1.yml` into
   `deploy/charts/polyopenstack/crds/`.
3. Tag and push. Nothing to bump in the files: the chart version, its appVersion and the image
   tags all come from the tag (`helm package --version`, CI image tag).

   ```bash
   git tag -a vX.Y.Z -m vX.Y.Z && git push origin vX.Y.Z
   ```

4. Wait for the `ci` workflow of the tag: the `release` job creates the GitHub release.
5. Check on the cluster that the release installs and re-installs (test T13):

   ```bash
   curl -sfL https://raw.githubusercontent.com/DimMarr/poly-openstack/main/install.sh | sh
   ```

## One-time setup

GHCR creates packages **private**. The cluster pulls anonymously, so after the first publication
make each package public (GitHub, *Packages* → package → *Package settings* → *Change
visibility*): `polyopenstack-api`, `polyopenstack-operator`, `polyopenstack-console` and
`charts/polyopenstack`. The images carry `org.opencontainers.image.source`, which links the
packages to the repository.

## Development installation

Without a release, install from a checkout (images built from `main`, tag `latest`):

```bash
POLYOPENSTACK_SRC=$PWD POLYOPENSTACK_CHART=deploy/charts/polyopenstack ./install.sh
```
