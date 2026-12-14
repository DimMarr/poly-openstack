#!/bin/sh
# Spike #3: a local-path PVC keeps its data when the pod using it is recreated.
set -eu
NS=spike-local-path
trap 'kubectl delete namespace "$NS" --wait=false >/dev/null 2>&1 || true' EXIT
kubectl create namespace "$NS" >/dev/null
kubectl -n "$NS" apply -f - >/dev/null <<'YAML'
apiVersion: v1
kind: PersistentVolumeClaim
metadata: { name: data }
spec:
  accessModes: [ReadWriteOnce]
  resources: { requests: { storage: 64Mi } }
YAML
pod() {
  kubectl -n "$NS" apply -f - >/dev/null <<YAML
apiVersion: v1
kind: Pod
metadata: { name: $1 }
spec:
  restartPolicy: Never
  securityContext: { runAsNonRoot: true, runAsUser: 1000, fsGroup: 1000, seccompProfile: { type: RuntimeDefault } }
  containers:
    - name: c
      image: docker.io/library/busybox:1.37
      command: [sh, -c, "$2"]
      securityContext: { allowPrivilegeEscalation: false, capabilities: { drop: [ALL] } }
      volumeMounts: [{ name: data, mountPath: /data }]
  volumes: [{ name: data, persistentVolumeClaim: { claimName: data } }]
YAML
  kubectl -n "$NS" wait pod/"$1" --for=jsonpath='{.status.phase}'=Succeeded --timeout=180s >/dev/null
}
pod writer 'echo persisted-$(date +%s) > /data/proof && cat /data/proof'
written="$(kubectl -n "$NS" logs writer)"
kubectl -n "$NS" delete pod writer >/dev/null
pod reader 'cat /data/proof'
read_back="$(kubectl -n "$NS" logs reader)"
pv="$(kubectl -n "$NS" get pvc data -o jsonpath='{.spec.volumeName}')"
echo "pv=$pv path=$(kubectl get pv "$pv" -o jsonpath='{.spec.hostPath.path}{.spec.local.path}')"
echo "written=$written read=$read_back"
[ "$written" = "$read_back" ] && echo "RESULT: PASS" || { echo "RESULT: FAIL"; exit 1; }
