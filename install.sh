#!/bin/sh
# Poly-OpenStack one-line installer (docs/adr/0014-one-line-installation.md).
#
#   curl -sfL https://raw.githubusercontent.com/DimMarr/poly-openstack/main/install.sh | sh
#
# Requirements on the machine running it: kubectl and helm configured as cluster-admin, openssl.
# Every step is idempotent: re-running it changes nothing that already exists (test T13).
set -eu

# --- Configuration (pinned versions: keep in sync with deploy/addons/versions.env) -------------
POLYOPENSTACK_OWNER="${POLYOPENSTACK_OWNER:-dimmarr}"
POLYOPENSTACK_VERSION="${POLYOPENSTACK_VERSION:-main}"
LOCAL_PATH_PROVISIONER_VERSION=v0.0.39
KUBEVIRT_VERSION=v1.10.0
CDI_VERSION=v1.67.0

# POLYOPENSTACK_SRC: use a local checkout instead of downloading (development).
POLYOPENSTACK_SRC="${POLYOPENSTACK_SRC:-}"
# POLYOPENSTACK_CHART: Helm chart reference; a local path is accepted (development).
POLYOPENSTACK_CHART="${POLYOPENSTACK_CHART:-oci://ghcr.io/${POLYOPENSTACK_OWNER}/charts/polyopenstack}"
RAW_BASE="https://raw.githubusercontent.com/DimMarr/poly-openstack/${POLYOPENSTACK_VERSION}"
NS=polyopenstack-system

# --- Helpers ----------------------------------------------------------------------------------
log()  { printf '\033[1;34m==>\033[0m %s\n' "$*"; }
fail() { printf '\033[1;31mERROR:\033[0m %s\n' "$*" >&2; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || fail "'$1' is required but not found in PATH."; }

# Applies a manifest from the repository (local checkout or raw URL pinned to the version).
apply_repo_file() {
  if [ -n "$POLYOPENSTACK_SRC" ]; then
    kubectl apply --server-side --field-manager=polyopenstack-install -f "$POLYOPENSTACK_SRC/$1"
  else
    kubectl apply --server-side --field-manager=polyopenstack-install -f "$RAW_BASE/$1"
  fi
}

ensure_namespace() { # name [label=value...]
  ns="$1"; shift
  kubectl create namespace "$ns" --dry-run=client -o yaml \
    | kubectl apply --server-side --field-manager=polyopenstack-install -f - >/dev/null
  [ $# -gt 0 ] && kubectl label namespace "$ns" --overwrite "$@" >/dev/null
  return 0
}

secret_exists() { kubectl -n "$NS" get secret "$1" >/dev/null 2>&1; }

random_password() { openssl rand -base64 24 | tr -d '/+=' | cut -c1-24; }

# --- 0. Checks --------------------------------------------------------------------------------
check_prerequisites() {
  log "Checking prerequisites"
  need kubectl; need helm; need openssl; need curl
  kubectl auth can-i '*' '*' --all-namespaces >/dev/null 2>&1 \
    || fail "The current kubeconfig is not cluster-admin."
  kubectl -n kube-system get daemonset cilium >/dev/null 2>&1 \
    || fail "Cilium is required as CNI (network isolation relies on CiliumNetworkPolicy)."
  NODE_IP="$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}')"
  KUBE_PUBLIC_URL="$(kubectl config view --minify -o jsonpath='{.clusters[0].cluster.server}')"
  [ -n "$NODE_IP" ] || fail "Cannot determine a node IP."
}

# --- 1-2. Storage -----------------------------------------------------------------------------
install_storage() {
  log "local-path-provisioner ${LOCAL_PATH_PROVISIONER_VERSION}"
  ensure_namespace local-path-storage pod-security.kubernetes.io/enforce=privileged
  # Data under /var, the writable and persistent partition on Talos (docs/adr/0007).
  curl -sfL "https://raw.githubusercontent.com/rancher/local-path-provisioner/${LOCAL_PATH_PROVISIONER_VERSION}/deploy/local-path-storage.yaml" \
    | sed 's#/opt/local-path-provisioner#/var/local-path-provisioner#' \
    | kubectl apply --server-side --field-manager=polyopenstack-install -f -
  kubectl annotate storageclass local-path --overwrite \
    storageclass.kubernetes.io/is-default-class=true >/dev/null
  kubectl -n local-path-storage rollout status deployment/local-path-provisioner --timeout=180s
}

# --- 3. KubeVirt ------------------------------------------------------------------------------
install_kubevirt() {
  log "KubeVirt ${KUBEVIRT_VERSION}"
  ensure_namespace kubevirt pod-security.kubernetes.io/enforce=privileged
  kubectl apply --server-side --force-conflicts --field-manager=polyopenstack-install -f \
    "https://github.com/kubevirt/kubevirt/releases/download/${KUBEVIRT_VERSION}/kubevirt-operator.yaml"
  # Adopts an existing CR named "kubevirt" instead of creating a second one.
  # No feature gate needed in v1.10.0: DeclarativeHotplugVolumes and Snapshot are Beta (on by
  # default), AutoResourceLimitsGate is GA; HotplugVolumes is deprecated (docs/adr/0011).
  kubectl apply --server-side --force-conflicts --field-manager=polyopenstack-install -f - <<'EOF'
apiVersion: kubevirt.io/v1
kind: KubeVirt
metadata:
  name: kubevirt
  namespace: kubevirt
spec:
  certificateRotateStrategy: {}
  configuration:
    developerConfiguration: {}
  workloadUpdateStrategy:
    workloadUpdateMethods: [LiveMigrate]
EOF
  kubectl -n kubevirt wait kubevirt/kubevirt --for=condition=Available --timeout=600s

  # Without /dev/kvm on any node, fall back to software emulation (slow but functional).
  # virt-handler registers the device plugin shortly after KubeVirt becomes Available: wait for it.
  kubectl -n kubevirt rollout status daemonset/virt-handler --timeout=300s
  kvm=""
  for _ in 1 2 3 4 5 6 7 8 9 10 11 12; do
    kvm="$(kubectl get nodes -o jsonpath='{.items[*].status.allocatable.devices\.kubevirt\.io/kvm}')"
    [ -n "$kvm" ] && [ "$kvm" != 0 ] && break
    sleep 5
  done
  if [ -z "$kvm" ] || [ "$kvm" = 0 ]; then
    log "No node exposes /dev/kvm: enabling KubeVirt software emulation"
    kubectl -n kubevirt patch kubevirt kubevirt --type=merge \
      -p '{"spec":{"configuration":{"developerConfiguration":{"useEmulation":true}}}}'
  fi
}

# --- 4. CDI -----------------------------------------------------------------------------------
install_cdi() {
  log "CDI ${CDI_VERSION}"
  ensure_namespace cdi pod-security.kubernetes.io/enforce=privileged
  kubectl apply --server-side --force-conflicts --field-manager=polyopenstack-install -f \
    "https://github.com/kubevirt/containerized-data-importer/releases/download/${CDI_VERSION}/cdi-operator.yaml"
  kubectl apply --server-side --force-conflicts --field-manager=polyopenstack-install -f \
    "https://github.com/kubevirt/containerized-data-importer/releases/download/${CDI_VERSION}/cdi-cr.yaml"
  kubectl wait cdi/cdi --for=condition=Available --timeout=600s
}

# --- 5. Catalog -------------------------------------------------------------------------------
install_catalog() {
  log "Catalog (flavors and images)"
  ensure_namespace polyopenstack-images app.kubernetes.io/managed-by=polyopenstack
  apply_repo_file deploy/catalog/flavors/polyopenstack-flavors.yaml
  # TODO(step 6 of the implementation plan): deploy/catalog/images/*.yaml
}

# --- 6. Secrets (created once, never regenerated) ---------------------------------------------
create_secrets() {
  log "Secrets"
  ensure_namespace "$NS" app.kubernetes.io/managed-by=polyopenstack \
    pod-security.kubernetes.io/enforce=baseline

  secret_exists polyopenstack-bootstrap || kubectl -n "$NS" create secret generic polyopenstack-bootstrap \
    --from-literal=password="$(random_password)"
  secret_exists polyopenstack-postgres || kubectl -n "$NS" create secret generic polyopenstack-postgres \
    --from-literal=password="$(random_password)"

  if ! secret_exists polyopenstack-jwt; then
    tmp="$(mktemp -d)"
    openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$tmp/key.pem" 2>/dev/null
    openssl pkey -in "$tmp/key.pem" -pubout -out "$tmp/pub.pem"
    kubectl -n "$NS" create secret generic polyopenstack-jwt \
      --from-file=privateKey.pem="$tmp/key.pem" --from-file=publicKey.pem="$tmp/pub.pem"
    rm -rf "$tmp"
  fi

  if ! secret_exists polyopenstack-tls; then
    tmp="$(mktemp -d)"
    openssl req -x509 -newkey rsa:2048 -nodes -days 825 -subj "/CN=polyopenstack" \
      -addext "subjectAltName=IP:${NODE_IP}" \
      -keyout "$tmp/tls.key" -out "$tmp/tls.crt" 2>/dev/null
    kubectl -n "$NS" create secret tls polyopenstack-tls --cert="$tmp/tls.crt" --key="$tmp/tls.key"
    rm -rf "$tmp"
  fi
}

# --- 7. Poly-OpenStack -----------------------------------------------------------------------------
install_polyopenstack() {
  log "Poly-OpenStack ${POLYOPENSTACK_VERSION}"
  version_flag=""
  case "$POLYOPENSTACK_CHART" in oci://*) [ "$POLYOPENSTACK_VERSION" = main ] || version_flag="--version ${POLYOPENSTACK_VERSION#v}";; esac
  # shellcheck disable=SC2086
  helm upgrade --install polyopenstack "$POLYOPENSTACK_CHART" $version_flag \
    --namespace "$NS" \
    --set image.owner="$POLYOPENSTACK_OWNER" \
    --set kube.publicUrl="$KUBE_PUBLIC_URL" \
    --wait --timeout 10m
}

# --- 8. Summary -------------------------------------------------------------------------------
summary() {
  port="$(kubectl -n "$NS" get service polyopenstack-console \
    -o jsonpath='{.spec.ports[?(@.name=="https")].nodePort}' 2>/dev/null || true)"
  log "Poly-OpenStack is ready: https://${NODE_IP}:${port:-30443}"
  printf '    Admin user: admin\n    Password:   kubectl -n %s get secret polyopenstack-bootstrap -o jsonpath=%s | base64 -d; echo\n' \
    "$NS" "'{.data.password}'"
}

# Without arguments (the curl | sh case) every step runs. Development: ./install.sh install_cdi …
if [ $# -gt 0 ]; then
  check_prerequisites
  for step in "$@"; do "$step"; done
else
  check_prerequisites
  install_storage
  install_kubevirt
  install_cdi
  install_catalog
  create_secrets
  install_polyopenstack
  summary
fi
