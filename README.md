# Poly-OpenStack

**A self-service private cloud on Kubernetes**: virtual machines, containers, volumes and
networking for every user, from a web console, without YAML or kubectl.

```bash
curl -sfL https://raw.githubusercontent.com/DimMarr/poly-openstack/main/install.sh | sh
```

Run it from a machine with `kubectl`, `helm` and `openssl` and a cluster-admin kubeconfig, against
a bare cluster (Cilium as pod network, nothing else). The script installs everything, then prints
the console URL (`https://<node IP>:30443`) and the command that reads the initial `admin`
password. Running it again changes nothing that already exists.

[![ci](https://github.com/DimMarr/poly-openstack/actions/workflows/ci.yml/badge.svg)](https://github.com/DimMarr/poly-openstack/actions/workflows/ci.yml)

> **Status: in development.** Progress is tracked in the
> [issues and milestones](https://github.com/DimMarr/poly-openstack/milestones).
> Student project (DO4, Polytech Montpellier, 2026–2027), not affiliated with the OpenStack
> project or the OpenInfra Foundation.

---

## What it does

Poly-OpenStack is the "product" layer that Kubernetes lacks to behave like OpenStack.
The administrator creates accounts; each user gets an isolated namespace with a quota and works
from the console or with kubectl, with exactly the same rights.

| OpenStack | Poly-OpenStack |
|-----------|----------------|
| Keystone | Accounts created by the admin, namespace and quota per user, downloadable kubeconfig in the user's name |
| Nova, Glance | VMs from an OS image and an admin-defined flavor, with an SSH key: start, stop, restart, delete |
| Zun, Magnum | Single pods or Deployments (image, replicas, env, ports): scale, update, delete |
| Placement | CPU and memory requests for VMs and containers, enforced by quotas |
| Cinder | Volumes: create, attach to a VM or a container, detach |
| Neutron | Security groups (closed by default, users open their own ports) and external exposure |
| Nova (admin) | Nodes, their resources and workloads, one-click live migration |
| Horizon | Web console with state, address and node of every VM and pod, updated in real time |

Guarantees:

- **Kubernetes enforces the rights.** The API acts on behalf of the user through impersonation:
  a forged request against another namespace is refused by Kubernetes itself.
- **Kubernetes is the source of truth.** Accounts, quotas, VMs and volumes are Kubernetes
  resources, re-read on every request. PostgreSQL only stores password hashes, sessions and the
  audit log. The API can be restarted or replicated without losing anything.
- **Isolated tenants.** A user's VMs and pods cannot reach another user's, whatever network
  policies the user writes.

## Architecture

```mermaid
flowchart LR
  browser([Browser]) -- "HTTPS :30443" --> console["Console<br/>React + Nginx"]
  console -- "/api, /ws" --> api["API<br/>Quarkus ×2"]
  kubectl([kubectl]) -- "x509 :6443" --> kas
  api -- "impersonated calls" --> kas[(kube-apiserver<br/>RBAC, quotas)]
  api --> pg[(PostgreSQL<br/>hashes, sessions, audit)]
  ctrl["PolyUser controller<br/>Quarkus"] -- "watch PolyUser,<br/>create namespace, quota,<br/>RBAC, policies, kubeconfig" --> kas
  kas --> vm["VMs (KubeVirt)<br/>pods, volumes"]
  client([External client]) -- "node IP:NodePort" --> vm
```

| Component | Role |
|-----------|------|
| `polyopenstack-console` | React single-page app, served by Nginx, which also terminates TLS and proxies `/api` and `/ws` |
| `polyopenstack-api` | Stateless REST + WebSocket API (Quarkus); every user action goes through impersonation |
| `polyopenstack-operator` | Controller of the `PolyUser` custom resource: namespace, quota, RBAC, network policies, kubeconfig |
| `polyopenstack-postgres` | Technical data only |
| KubeVirt + CDI | Virtual machines, image import and cloning |
| local-path-provisioner | Default StorageClass |

Full specification (in French): [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Tool choices

Each choice is justified in an Architecture Decision Record: [docs/adr/](docs/adr/README.md).

| Need | Choice | Why | Rejected | ADR |
|------|--------|-----|----------|-----|
| Virtual machines | KubeVirt | A VM is a pod: same scheduling, quotas and policies; native live migration | — | [0012](docs/adr/0012-vm-images-and-flavors.md) |
| VM images | CDI `DataSource` | Image import with progress, one clone per VM | `containerDisk` (no persistent disk) | [0012](docs/adr/0012-vm-images-and-flavors.md) |
| Flavors | `VirtualMachineClusterInstancetype` | Native KubeVirt object, managed by the admin | Flavors in a database (breaks source of truth) | [0012](docs/adr/0012-vm-images-and-flavors.md) |
| Storage | local-path-provisioner | Works on a bare Talos cluster, tiny footprint | Longhorn (needs a custom Talos image), Rook-Ceph (dedicated disk) | [0007](docs/adr/0007-storage-local-path.md) |
| Network isolation | Cilium cluster-wide deny policy per tenant + namespace policies | Deny rules users cannot override; `world` entity for security groups | Standard `NetworkPolicy` (no deny) | [0009](docs/adr/0009-network-isolation.md) |
| Floating IP | `NodePort` Service | The cluster has no spare IP | `LoadBalancer` (needs IPs) | [0010](docs/adr/0010-workload-exposure-nodeport.md) |
| Console entry point | Nginx on a fixed NodePort | No dependency on Cilium Ingress, no extra component | Cilium Ingress, Traefik | [0008](docs/adr/0008-console-exposure-nodeport.md) |
| Accounts | `PolyUser` CRD + controller | Accounts are Kubernetes resources, reconciled idempotently | Imperative creation by the API | [0005](docs/adr/0005-polyuser-controller.md) |
| Rights | Kubernetes impersonation | Kubernetes, not our code, applies RBAC and quotas | Checks in the API | [0004](docs/adr/0004-authorization-by-impersonation.md) |
| kubectl access | x509 certificate through the CSR API | Native, no identity provider | OIDC (bonus) | [0006](docs/adr/0006-user-credentials-x509-csr.md) |
| Technical database | PostgreSQL | Password hashes, revocable sessions, queryable audit log | Secrets only | [0003](docs/adr/0003-kubernetes-source-of-truth.md) |
| Real time | WebSocket signals, data re-read through REST | No data outside RBAC, stateless replicas | Polling, object snapshots | [0013](docs/adr/0013-real-time-events.md) |
| API and controller | Quarkus 3, Java 21 | Operator SDK, Kubernetes client and Jib in one platform | Spring Boot | [0002](docs/adr/0002-stack-and-repository-layout.md) |
| Console | React, Vite, TypeScript, TanStack Query | Imposed React; query invalidation fits the real-time model | — | [0002](docs/adr/0002-stack-and-repository-layout.md) |
| Installation | `install.sh` + Helm chart on GHCR (OCI) | One line, no local checkout, re-runnable | helmfile, Argo CD | [0014](docs/adr/0014-one-line-installation.md) |
| GPU | Not implemented | The cluster has no GPU | — | — |

## Constraints of our cluster

The course cluster is a single Talos node (6 vCPU, 7.4 GiB RAM, 34 GB disk) with one public IP,
and no other machine is available.

- **Live migration** is implemented but refused with a clear message, since there is no other
  node to migrate to ([ADR 0015](docs/adr/0015-single-node-cluster.md)).
- **Exposure** uses `<node IP>:<port>` instead of a floating IP
  ([ADR 0010](docs/adr/0010-workload-exposure-nodeport.md)).
- **Capacity**: flavors and images are small; a handful of VMs fit.

## Using it

1. Open `https://<node IP>:30443` and accept the self-signed certificate (replaceable: Secret
   `polyopenstack-system/polyopenstack-tls`).
2. Log in as `admin` with the password printed by the installer, create users and set their quotas.
3. Users log in, launch VMs and containers, and download their kubeconfig from the console:

   ```bash
   export KUBECONFIG=~/Downloads/kubeconfig-alice.yaml
   kubectl get vms,pods        # namespace user-alice; any other namespace is Forbidden
   ```

## Repository layout

```
install.sh            one-line installer
model/                shared Java types (PolyUser CRD, naming constants)
operator/             PolyUser controller (Quarkus operator SDK)
api/                  REST + WebSocket API (Quarkus)
console/              web console (React + Vite), Nginx image
deploy/charts/        Helm chart (CRD, RBAC, admission policies, components)
deploy/catalog/       flavors and OS images
deploy/addons/        pinned versions of local-path-provisioner, KubeVirt, CDI
tests/e2e/            acceptance tests T1–T14
website/              presentation page
docs/                 specification, ADRs, subject
```

## Development

Requirements: Java 21+, Node 22+, Docker or Podman (Quarkus Dev Services), `kubectl`, `helm`.

```bash
./mvnw verify                                  # build and Java tests
./mvnw quarkus:dev -pl operator                # controller against the current kubeconfig
./mvnw quarkus:dev -pl api                     # API, PostgreSQL started by Dev Services
cd console && npm install && npm run dev       # console, proxies /api and /ws to :8080
helm lint deploy/charts/polyopenstack
POLYOPENSTACK_SRC=$PWD POLYOPENSTACK_CHART=deploy/charts/polyopenstack ./install.sh   # install from the checkout
tests/e2e/run.sh                               # acceptance tests (modify the cluster)
```

Commits follow [Conventional Commits](https://www.conventionalcommits.org/). Any structural
decision comes with an ADR ([template](docs/adr/template.md)).

Container images and the Helm chart are published to GHCR by
[GitHub Actions](.github/workflows/ci.yml): `ghcr.io/dimmarr/polyopenstack-{api,operator,console}`
and `oci://ghcr.io/dimmarr/charts/polyopenstack`.
