# Spikes (milestone M0)

Throwaway checks of the cluster assumptions, kept so they can be re-run on another cluster.
Each script creates its own `spike-*` namespaces and deletes them at the end. They modify the
cluster of the current kubeconfig: run them knowingly. Results are recorded in the ADRs.

| Script | Issue | Checks |
|--------|-------|--------|
| `m0-csr.sh` | #1 | CSR round trip with the `kube-apiserver-client` signer |
| `m0-nodeport.sh` | #2 | NodePort reachability from the machine running the script |
| `m0-local-path.sh` | #3 | local-path PVC persistence across pod recreation |
| `m0-vm-local-path.sh` | #3, #5 | CDI import + KubeVirt VM booting on `local-path` |
| `m0-cilium.sh` | #4 | tenant deny policy vs user allow-all, `world` identity of NodePort traffic |
