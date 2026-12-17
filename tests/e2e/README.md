# Acceptance tests

One script per test of `docs/ARCHITECTURE.md` section 14: `t1.sh` … `t14.sh`, exit code 0 on
success. Each feature is delivered with its test. Tests create accounts prefixed `e2e-` and delete
them at the end.

| Test | Requirement | Notes |
|------|-------------|-------|
| T1 | R1, R2, R7 | account materialisation, CRD validation, quota change, suspension, admin account, deletion without leftovers |
| T2–T4 | R4, R5 | T4 also: allow-all CNP written by alice must not open bob ([ADR 0009](../../docs/adr/0009-network-isolation.md)) |
| T3 | R4 | through the API: the 403 must come from Kubernetes (`details.source`) and name alice; impersonation headers sent by the client are ignored ([ADR 0020](../../docs/adr/0020-api-errors-and-sessions.md)) |
| T5 | R3, R6 | synchronous (VM count, refused by Kubernetes) and pre-flight (memory, nothing created) paths ([ADR 0011](../../docs/adr/0011-quotas-and-clear-errors.md), [0021](../../docs/adr/0021-vm-launcher-limits-and-preflight.md)); boots one Alpine VM |
| T6 | R5 | alice and bob reach their own pods, never each other's: by default, with security groups open to `world`, and with allow-all policies on both sides |
| T7 | R5, R12 | SSH from the test machine (which must be outside the cluster) to a VM through its NodePort, only while a security group opens port 22 and without restart; bob blocked; a Deployment exposed and opened in one call; NodePort quota; exposures deleted with their target ([ADR 0010](../../docs/adr/0010-workload-exposure-nodeport.md), [0023](../../docs/adr/0023-security-groups-and-exposures.md)); about 4 min |
| T8 | R8, R10, R14 | one VM per ready image, in turn: running with IP and node, SSH from a pod of the namespace as the image's default user (key injection), stop/start/restart (new VMI), delete with its root disk; about 10 min on the course node |
| T9 | R9, R10, R14 | a Deployment scaled 1 to 3, every pod with IP and node, image and environment changed, quota refusals (pre-flight and asynchronous), bad image reported, deleted with its pods; a single pod |
| T10 | R11 | a volume hotplugged into a running VM (formatted and written in the guest), kept across stop/start, detached, then attached to a Deployment and to a single pod; refused while in use; a plain PVC only on a stopped VM ([ADR 0022](../../docs/adr/0022-volumes-and-attachment.md)); about 5 min |
| T12 | R16 | both API replicas answer the same session with the same list; an API pod deleted during use costs no request |
| T11 | R13 | single node: asserts the clear refusal; multi-node: asserts the migration ([ADR 0015](../../docs/adr/0015-single-node-cluster.md)) |

Tests source `lib.sh` (account creation, kubeconfig extraction, API calls, assertions); they need
the controller and API of the same version as the chart. API tests reach the console's NodePort
(`https://<node>:30443/api/v1`) and log in as `admin` with the bootstrap password; set
`POLYOPENSTACK_API` (e.g. `http://localhost:8080/api/v1` for `./mvnw quarkus:dev -pl api`) and
`POLYOPENSTACK_ADMIN_PASSWORD` to target another API. Accounts created through the API get a
random suffix: the API reserves a deleted name for 90 days.

Platform checks, not numbered tests:

- `api-accounts.sh`: accounts through the API (initial admin, sessions and revocation, creation,
  quota change, suspension, password change, kubeconfig download used with kubectl, deletion and
  90-day name reservation, account deleted with kubectl, audit log).

- `rbac-admission.sh`: the chart's ClusterRoles match section 9.2 (`kubectl auth can-i` as a
  user bound like the controller binds them) and the ValidatingAdmissionPolicies refuse
  `externalIPs`/`LoadBalancer`/`ExternalName` Services and changes to the protected baseline
  policy. Runs without the controller; uses the scratch namespaces `e2e-rbac` and
  `e2e-rbac-other`.
