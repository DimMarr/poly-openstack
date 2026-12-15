# Acceptance tests

One script per test of `docs/ARCHITECTURE.md` section 14: `t1.sh` … `t14.sh`, exit code 0 on
success. Each feature is delivered with its test. Tests create accounts prefixed `e2e-` and delete
them at the end.

| Test | Requirement | Notes |
|------|-------------|-------|
| T1 | R1, R2, R7 | account materialisation, CRD validation, quota change, suspension, admin account, deletion without leftovers |
| T2–T4 | R4, R5 | T4 also: allow-all CNP written by alice must not open bob ([ADR 0009](../../docs/adr/0009-network-isolation.md)) |
| T5 | R3, R6 | synchronous (VM count) and pre-flight (memory) paths ([ADR 0011](../../docs/adr/0011-quotas-and-clear-errors.md)) |
| T11 | R13 | single node: asserts the clear refusal; multi-node: asserts the migration ([ADR 0015](../../docs/adr/0015-single-node-cluster.md)) |

Tests source `lib.sh` (account creation, kubeconfig extraction, assertions); they need the
controller of the same version as the chart.

Platform checks, not numbered tests:

- `rbac-admission.sh`: the chart's ClusterRoles match section 9.2 (`kubectl auth can-i` as a
  user bound like the controller binds them) and the ValidatingAdmissionPolicies refuse
  `externalIPs`/`LoadBalancer`/`ExternalName` Services and changes to the protected baseline
  policy. Runs without the controller; uses the scratch namespaces `e2e-rbac` and
  `e2e-rbac-other`.
