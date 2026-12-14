# PolyCloud

```bash
curl -sfL https://raw.githubusercontent.com/DimMarr/polycloud/main/install.sh | sh
```

Run it from a machine with `kubectl`, `helm` and `openssl`, using a cluster-admin kubeconfig.
At the end the script prints the console URL (`https://<node IP>:30443`) and the command that
reads the initial `admin` password. Re-running it changes nothing that already exists.

PolyCloud turns a Kubernetes cluster into a self-service private cloud, like OpenStack: users log
in to a web console and, in their own namespace, run virtual machines and containers, create
volumes, open ports and expose their workloads, without YAML or kubectl.

> Status: bootstrap. See the implementation plan in
> [docs/ARCHITECTURE.md § 15](docs/ARCHITECTURE.md#15-ordre-dimplémentation-conseillé).

## Choices

Every choice is justified in an Architecture Decision Record: [docs/adr/](docs/adr/README.md).

| Need | Choice | Why (short) | ADR |
|------|--------|-------------|-----|
| Virtual machines | KubeVirt | VM = pod, live migration, de facto standard | [0012](docs/adr/0012-vm-images-and-flavors.md) |
| VM images | CDI DataSources | Import with progress, clone per VM | [0012](docs/adr/0012-vm-images-and-flavors.md) |
| Storage | local-path-provisioner | No Talos change needed, tiny footprint, single node | [0007](docs/adr/0007-storage-local-path.md) |
| Network isolation | Cilium cluster-wide deny + namespace policies | Deny rules users cannot override | [0009](docs/adr/0009-network-isolation.md) |
| Floating IP | NodePort Service | No spare IP on the cluster | [0010](docs/adr/0010-workload-exposure-nodeport.md) |
| Console entry point | Nginx on a fixed NodePort | Cilium Ingress is disabled; no extra component | [0008](docs/adr/0008-console-exposure-nodeport.md) |
| Accounts | `PolyUser` CRD + Quarkus controller | Accounts are Kubernetes resources, idempotent | [0005](docs/adr/0005-polyuser-controller.md) |
| Rights | Kubernetes impersonation | Kubernetes, not our code, enforces RBAC and quotas | [0004](docs/adr/0004-authorization-by-impersonation.md) |
| kubectl access | x509 certificates via the CSR API | Native, same identity as the console | [0006](docs/adr/0006-user-credentials-x509-csr.md) |
| Technical database | PostgreSQL | Password hashes, sessions, queryable audit log | [0003](docs/adr/0003-kubernetes-source-of-truth.md) |
| Real time | WebSocket signals + REST re-read | No data outside RBAC, stateless replicas | [0013](docs/adr/0013-real-time-events.md) |
| Installation | `install.sh` + Helm chart on GHCR (OCI) | One line, no local checkout needed | [0014](docs/adr/0014-one-line-installation.md) |
| GPU | Not implemented | The cluster has no GPU | — |

### Known limits of the course cluster

One node (no other machine available), no spare IP, 34 GB disk. Live migration is implemented
but refused with a clear message since there is no other node
([ADR 0015](docs/adr/0015-single-node-cluster.md)); Longhorn would require changing the Talos
image, which the one-line install on a bare cluster forbids ([ADR 0007](docs/adr/0007-storage-local-path.md));
workloads are reached on `<node IP>:<port>`; only a handful of VMs fit.

## Development

```bash
./mvnw verify                          # build + Java tests
./mvnw quarkus:dev -pl operator        # controller against the current kubeconfig
./mvnw quarkus:dev -pl api             # API (PostgreSQL via Dev Services)
cd console && npm install && npm run dev
POLYCLOUD_SRC=$PWD POLYCLOUD_CHART=deploy/charts/polycloud ./install.sh   # install from the checkout
tests/e2e/run.sh                       # acceptance tests
```

Repository layout and conventions: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) § 6–7.
