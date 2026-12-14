#!/bin/sh
# Spike #2: a NodePort Service (30443, the console port of docs/adr/0008) is reachable from the
# machine running this script. Run it from the school network to validate the real path.
set -eu
NS=spike-nodeport
PORT="${SPIKE_NODEPORT:-30443}"
trap 'kubectl delete namespace "$NS" --wait=false >/dev/null 2>&1 || true' EXIT
kubectl create namespace "$NS" >/dev/null
kubectl -n "$NS" apply -f - >/dev/null <<YAML
apiVersion: v1
kind: Pod
metadata: { name: echo, labels: { app: echo } }
spec:
  containers:
    - name: web
      image: docker.io/nginxinc/nginx-unprivileged:1.29-alpine
      ports: [{ containerPort: 8080 }]
---
apiVersion: v1
kind: Service
metadata: { name: echo }
spec:
  type: NodePort
  selector: { app: echo }
  ports: [{ port: 8080, targetPort: 8080, nodePort: $PORT }]
YAML
kubectl -n "$NS" wait pod/echo --for=condition=Ready --timeout=180s >/dev/null
ip="$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}')"
# Cilium programs the NodePort a few seconds after the endpoint becomes ready: retry.
code=""
for _ in $(seq 1 15); do
  code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "http://$ip:$PORT/" || true)"
  [ "$code" = 200 ] && break; sleep 2
done
if [ "$code" = 200 ]; then
  echo "http://$ip:$PORT/ -> $code"; echo "RESULT: PASS"
else
  echo "http://$ip:$PORT/ unreachable (code ${code:-none})"; echo "RESULT: FAIL"; exit 1
fi
