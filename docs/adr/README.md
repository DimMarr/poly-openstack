# Architecture Decision Records

Format and rules: [0001](0001-record-architecture-decisions.md). New ADR: copy
[template.md](template.md), next number, link it below and in `docs/ARCHITECTURE.md` section 17.

| # | Decision | Status |
|---|----------|--------|
| [0001](0001-record-architecture-decisions.md) | Record architecture decisions | Accepted |
| [0002](0002-stack-and-repository-layout.md) | Stack and repository layout (Quarkus 3.40, generated KubeVirt models) | Accepted |
| [0003](0003-kubernetes-source-of-truth.md) | Kubernetes is the source of truth; PostgreSQL technical only | Accepted |
| [0004](0004-authorization-by-impersonation.md) | Authorization enforced by Kubernetes through impersonation | Accepted |
| [0005](0005-polyuser-controller.md) | PolyUser CRD + controller | Accepted |
| [0006](0006-user-credentials-x509-csr.md) | x509 credentials through the CSR API, 90 days, no name reuse | Accepted |
| [0007](0007-storage-local-path.md) | local-path-provisioner instead of Longhorn | Accepted |
| [0008](0008-console-exposure-nodeport.md) | Console behind a fixed NodePort instead of Cilium Ingress | Accepted |
| [0009](0009-network-isolation.md) | Cluster-wide deny policy per tenant + baseline; no externalIPs | Accepted |
| [0010](0010-workload-exposure-nodeport.md) | Floating IP = NodePort Service | Accepted |
| [0011](0011-quotas-and-clear-errors.md) | Quota pre-flight and asynchronous failure reporting | Accepted |
| [0012](0012-vm-images-and-flavors.md) | CDI DataSources, small images, labelled instancetypes | Accepted |
| [0013](0013-real-time-events.md) | WebSocket signals + REST re-read | Accepted |
| [0014](0014-one-line-installation.md) | install.sh + OCI chart, no Talos prerequisite | Accepted |
| [0015](0015-single-node-cluster.md) | Single node (permanent): migration implemented, refused clearly | Accepted |
| [0016](0016-node-resources-without-metrics-server.md) | Node view without metrics-server | Accepted |
| [0017](0017-project-name-poly-openstack.md) | Project name Poly-OpenStack, identifier `polyopenstack` | Accepted |
| [0018](0018-image-clone-authorization.md) | Image cloning authorized for each tenant's default ServiceAccount | Accepted |
| [0019](0019-baseline-admits-cdi.md) | Tenant baseline policy admits the CDI namespaces | Accepted |
| [0020](0020-api-errors-and-sessions.md) | API errors in French with stable codes; sessions checked on every request | Accepted |
| [0021](0021-vm-launcher-limits-and-preflight.md) | VM launcher memory limit equal to its request; VM quota pre-flight | Accepted |
| [0022](0022-volumes-and-attachment.md) | Volumes are blank DataVolumes; hotplug, Recreate for Deployments, single pods recreated | Accepted |
| [0023](0023-security-groups-and-exposures.md) | Security groups apply live; an exposure owns the group that opens its port | Accepted |
