#!/bin/sh
# Spike #4 (docs/adr/0009): a per-tenant CiliumClusterwideNetworkPolicy with deny rules keeps
# tenants apart even when both write allow-all policies, and external NodePort traffic is seen
# as the `world` entity (Cilium KPR, tunnel mode).
set -eu
A=spike-alice
B=spike-bob
NODEPORT="${SPIKE_NODEPORT:-30444}"
OWNER_LABEL=polyopenstack.polytech.fr/owner
fails=0

cleanup() {
  kubectl delete ccnp spike-tenant-alice spike-tenant-bob --ignore-not-found >/dev/null 2>&1 || true
  kubectl delete namespace "$A" "$B" --wait=false >/dev/null 2>&1 || true
}
trap cleanup EXIT

check() { # description expected(ok|blocked) ns pod url
  if kubectl -n "$3" exec "$4" -- wget -qO /dev/null -T 3 "$5" >/dev/null 2>&1; then got=ok; else got=blocked; fi
  if [ "$got" = "$2" ]; then echo "  ok   $1: $got"; else echo "  FAIL $1: expected $2, got $got"; fails=$((fails + 1)); fi
}
check_tcp() { # description expected(ok|blocked) ns pod host port
  if kubectl -n "$3" exec "$4" -- nc -w 3 "$5" "$6" </dev/null >/dev/null 2>&1; then got=ok; else got=blocked; fi
  if [ "$got" = "$2" ]; then echo "  ok   $1: $got"; else echo "  FAIL $1: expected $2, got $got"; fails=$((fails + 1)); fi
}
check_external() { # description expected url
  code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 4 "$3" || true)"
  if [ "$code" = 200 ]; then got=ok; else got=blocked; fi
  if [ "$got" = "$2" ]; then echo "  ok   $1: $got"; else echo "  FAIL $1: expected $2, got $got"; fails=$((fails + 1)); fi
}
settle() { sleep 6; }

for t in alice bob; do
  ns="spike-$t"
  kubectl create namespace "$ns" >/dev/null
  kubectl label namespace "$ns" "$OWNER_LABEL=$t" >/dev/null
  kubectl -n "$ns" apply -f - >/dev/null <<YAML
apiVersion: v1
kind: Pod
metadata: { name: web, labels: { app: web } }
spec:
  containers: [{ name: web, image: docker.io/nginxinc/nginx-unprivileged:1.29-alpine, ports: [{ containerPort: 8080 }] }]
---
apiVersion: v1
kind: Pod
metadata: { name: client }
spec:
  containers: [{ name: c, image: docker.io/library/busybox:1.37, command: [sleep, "3600"] }]
---
# Namespace baseline: default deny, allow same namespace, DNS and world egress.
apiVersion: cilium.io/v2
kind: CiliumNetworkPolicy
metadata: { name: baseline }
spec:
  endpointSelector: {}
  ingress: [{ fromEndpoints: [{}] }]
  egress:
    - toEndpoints: [{}]
    - toEndpoints: [{ matchLabels: { k8s:io.kubernetes.pod.namespace: kube-system, k8s-app: kube-dns } }]
      toPorts: [{ ports: [{ port: "53", protocol: ANY }] }]
    - toEntities: [world]
---
# Cluster-wide tenant isolation: deny to/from other tenant namespaces and to the nodes.
apiVersion: cilium.io/v2
kind: CiliumClusterwideNetworkPolicy
metadata: { name: spike-tenant-$t }
spec:
  endpointSelector:
    matchLabels: { k8s:io.kubernetes.pod.namespace: $ns }
  ingressDeny:
    - fromEndpoints:
        - matchExpressions:
            - { key: "k8s:io.cilium.k8s.namespace.labels.$OWNER_LABEL", operator: Exists }
            - { key: k8s:io.kubernetes.pod.namespace, operator: NotIn, values: [$ns] }
  egressDeny:
    - toEndpoints:
        - matchExpressions:
            - { key: "k8s:io.cilium.k8s.namespace.labels.$OWNER_LABEL", operator: Exists }
            - { key: k8s:io.kubernetes.pod.namespace, operator: NotIn, values: [$ns] }
    - toEntities: [host, remote-node]
YAML
done
kubectl -n "$A" wait pod --all --for=condition=Ready --timeout=180s >/dev/null
kubectl -n "$B" wait pod --all --for=condition=Ready --timeout=180s >/dev/null
settle

ip_a="$(kubectl -n "$A" get pod web -o jsonpath='{.status.podIP}')"
ip_b="$(kubectl -n "$B" get pod web -o jsonpath='{.status.podIP}')"
node="$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}')"

echo "1. Baseline + tenant deny"
check "alice -> alice" ok "$A" client "http://$ip_a:8080/"
check "alice -> bob" blocked "$A" client "http://$ip_b:8080/"
check "bob -> alice" blocked "$B" client "http://$ip_a:8080/"

echo "2. Both tenants write allow-all policies"
for ns in "$A" "$B"; do
  kubectl -n "$ns" apply -f - >/dev/null <<'YAML'
apiVersion: cilium.io/v2
kind: CiliumNetworkPolicy
metadata: { name: allow-all }
spec:
  endpointSelector: {}
  ingress: [{ fromEntities: [all] }]
  egress: [{ toEntities: [all] }]
YAML
done
settle
check "alice -> alice" ok "$A" client "http://$ip_a:8080/"
check "alice -> bob" blocked "$A" client "http://$ip_b:8080/"
check "bob -> alice" blocked "$B" client "http://$ip_a:8080/"
check_tcp "alice -> node (Talos apid tcp/50000)" blocked "$A" client "$node" 50000
check "alice -> internet (world)" ok "$A" client "http://example.com/"
kubectl -n "$A" delete cnp allow-all >/dev/null; kubectl -n "$B" delete cnp allow-all >/dev/null

echo "3. NodePort exposure of alice/web"
kubectl -n "$A" create service nodeport web --tcp=8080:8080 --node-port="$NODEPORT" >/dev/null
settle
check_external "outside -> alice NodePort, no security group" blocked "http://$node:$NODEPORT/"
kubectl -n "$A" apply -f - >/dev/null <<'YAML'
apiVersion: cilium.io/v2
kind: CiliumNetworkPolicy
metadata: { name: sg-web }
spec:
  endpointSelector: { matchLabels: { app: web } }
  ingress:
    - fromEntities: [world]
      toPorts: [{ ports: [{ port: "8080", protocol: TCP }] }]
YAML
settle
check_external "outside -> alice NodePort, port opened to world" ok "http://$node:$NODEPORT/"
check "bob -> alice NodePort (node IP)" blocked "$B" client "http://$node:$NODEPORT/"
check "alice -> own NodePort (node IP)" ok "$A" client "http://$node:$NODEPORT/"

if [ "$fails" -eq 0 ]; then echo "RESULT: PASS"; else echo "RESULT: FAIL ($fails)"; exit 1; fi
