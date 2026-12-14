#!/bin/sh
# Spike #1: issue a client certificate through the CSR API (signer kube-apiserver-client) and
# authenticate with it, exactly as the PolyUser controller will (docs/adr/0006).
set -eu
NAME=spike-csr-user
CSR=spike-csr
tmp="$(mktemp -d)"
trap 'kubectl delete csr "$CSR" --ignore-not-found >/dev/null; rm -rf "$tmp"' EXIT

openssl ecparam -name prime256v1 -genkey -noout -out "$tmp/key.pem"
openssl req -new -key "$tmp/key.pem" -subj "/CN=polyopenstack:$NAME/O=polyopenstack:users" -out "$tmp/req.pem"
kubectl apply -f - >/dev/null <<YAML
apiVersion: certificates.k8s.io/v1
kind: CertificateSigningRequest
metadata:
  name: $CSR
  labels: { app.kubernetes.io/managed-by: polyopenstack }
spec:
  signerName: kubernetes.io/kube-apiserver-client
  usages: [client auth]
  expirationSeconds: 7776000
  request: $(base64 -w0 < "$tmp/req.pem")
YAML
kubectl certificate approve "$CSR" >/dev/null
for _ in $(seq 1 30); do
  cert="$(kubectl get csr "$CSR" -o jsonpath='{.status.certificate}')"
  [ -n "$cert" ] && break; sleep 1
done
[ -n "$cert" ] || { echo "RESULT: FAIL (no certificate issued)"; exit 1; }
echo "$cert" | base64 -d > "$tmp/cert.pem"
openssl x509 -in "$tmp/cert.pem" -noout -subject -issuer -startdate -enddate

server="$(kubectl config view --minify -o jsonpath='{.clusters[0].cluster.server}')"
kubectl config view --minify --raw -o jsonpath='{.clusters[0].cluster.certificate-authority-data}' | base64 -d > "$tmp/ca.pem"
kc="$tmp/kubeconfig"
KUBECONFIG="$kc" kubectl config set-cluster c --server="$server" --certificate-authority="$tmp/ca.pem" --embed-certs >/dev/null
KUBECONFIG="$kc" kubectl config set-credentials u --client-certificate="$tmp/cert.pem" --client-key="$tmp/key.pem" --embed-certs >/dev/null
KUBECONFIG="$kc" kubectl config set-context c --cluster=c --user=u --namespace=default >/dev/null
KUBECONFIG="$kc" kubectl config use-context c >/dev/null
KUBECONFIG="$kc" kubectl auth whoami
# Without any binding the identity must have no rights at all.
if KUBECONFIG="$kc" kubectl get pods >/dev/null 2>&1; then echo "RESULT: FAIL (unexpected rights)"; exit 1; fi
echo "RESULT: PASS"
