#!/bin/sh
# Poly-OpenStack one-line installer (docs/adr/0014-one-line-installation.md).
#
#   curl -sfL https://raw.githubusercontent.com/DimMarr/poly-openstack/main/install.sh | sh
#
# Requirements on the machine running it: kubectl and helm configured as cluster-admin, openssl.
# Every step is idempotent: re-running it changes nothing that already exists (test T13).
#
# Environment:
#   POLYOPENSTACK_VERSION  release tag to install (default: the latest GitHub release); "main"
#                          installs the images built from main (development, needs a local chart)
#   POLYOPENSTACK_SRC      local checkout to read manifests from instead of GitHub (development)
#   POLYOPENSTACK_CHART    Helm chart reference; a local path is accepted (development)
set -eu

# --- Configuration (pinned versions: keep in sync with deploy/addons/versions.env) -------------
LOCAL_PATH_PROVISIONER_VERSION=v0.0.39
KUBEVIRT_VERSION=v1.10.0
CDI_VERSION=v1.67.0

REPO=DimMarr/poly-openstack
POLYOPENSTACK_OWNER="${POLYOPENSTACK_OWNER:-dimmarr}"
POLYOPENSTACK_VERSION="${POLYOPENSTACK_VERSION:-}"
POLYOPENSTACK_SRC="${POLYOPENSTACK_SRC:-}"
POLYOPENSTACK_CHART="${POLYOPENSTACK_CHART:-oci://ghcr.io/${POLYOPENSTACK_OWNER}/charts/polyopenstack}"
NS=polyopenstack-system
IMAGES_NS=polyopenstack-images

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

# Tag of the latest GitHub release, read from the redirect of /releases/latest (no API rate limit).
latest_release() {
  curl -sI "https://github.com/${REPO}/releases/latest" | tr -d '\r' \
    | sed -n 's#^[Ll]ocation: .*/releases/tag/##p'
}

resolve_version() {
  if [ -z "$POLYOPENSTACK_VERSION" ]; then
    if [ -n "$POLYOPENSTACK_SRC" ]; then
      POLYOPENSTACK_VERSION=main
    else
      POLYOPENSTACK_VERSION="$(latest_release)"
      [ -n "$POLYOPENSTACK_VERSION" ] \
        || fail "Cannot find the latest release of ${REPO}; set POLYOPENSTACK_VERSION=vX.Y.Z."
    fi
  fi
  RAW_BASE="https://raw.githubusercontent.com/${REPO}/${POLYOPENSTACK_VERSION}"
}

# --- 0. Checks --------------------------------------------------------------------------------
check_prerequisites() {
  log "Checking prerequisites"
  need kubectl; need helm; need openssl; need curl
  resolve_version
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
  # Workload updates: running VMs are live-migrated after a KubeVirt upgrade, never evicted. On a
  # single node no migration can happen: VMs keep their old launcher until restarted (docs/adr/0015).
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
  # virt-handler registers its device plugins shortly after it becomes ready. The "tun" device is
  # registered on every node, KVM or not: once it shows up, the absence of "kvm" is meaningful.
  kubectl -n kubevirt rollout status daemonset/virt-handler --timeout=300s
  tun=""; kvm=""; i=0
  while [ "$i" -lt 36 ]; do
    tun="$(kubectl get nodes -o jsonpath='{.items[*].status.allocatable.devices\.kubevirt\.io/tun}')"
    kvm="$(kubectl get nodes -o jsonpath='{.items[*].status.allocatable.devices\.kubevirt\.io/kvm}')"
    [ -n "$tun" ] && break
    i=$((i + 1)); sleep 5
  done
  [ -n "$tun" ] || fail "virt-handler did not register its devices on any node."
  if [ -z "$(echo "$kvm" | tr -d ' 0')" ]; then
    log "No node exposes /dev/kvm: enabling KubeVirt software emulation"
    kubectl -n kubevirt patch kubevirt kubevirt --type=merge \
      -p '{"spec":{"configuration":{"developerConfiguration":{"useEmulation":true}}}}'
    kubectl -n kubevirt wait kubevirt/kubevirt --for=condition=Available --timeout=600s
  fi
}

# --- 4. CDI -----------------------------------------------------------------------------------
install_cdi() {
  log "CDI ${CDI_VERSION}"
  ensure_namespace cdi pod-security.kubernetes.io/enforce=privileged
  kubectl apply --server-side --force-conflicts --field-manager=polyopenstack-install -f \
    "https://github.com/kubevirt/containerized-data-importer/releases/download/${CDI_VERSION}/cdi-operator.yaml"
  # Our own CR rather than the release's cdi-cr.yaml (same name "cdi": an existing one is adopted).
  # - HonorWaitForFirstConsumer: local-path is WaitForFirstConsumer; golden images request
  #   immediate binding instead (deploy/catalog/README.md).
  # - Small importer/cloner pods: clone pods run in the tenant namespace and count in its quota
  #   (docs/adr/0011-quotas-and-clear-errors.md). The API's pre-flight counts these values for each
  #   new volume: keep polyopenstack.volumes.importer-* of the API in sync.
  kubectl apply --server-side --force-conflicts --field-manager=polyopenstack-install -f - <<'YAML'
apiVersion: cdi.kubevirt.io/v1beta1
kind: CDI
metadata:
  name: cdi
spec:
  config:
    featureGates: [HonorWaitForFirstConsumer]
    scratchSpaceStorageClass: local-path
    podResourceRequirements:
      requests: { cpu: 100m, memory: 64Mi }
      limits: { cpu: "1", memory: 512Mi }
  imagePullPolicy: IfNotPresent
  infra:
    nodeSelector: { kubernetes.io/os: linux }
  workload:
    nodeSelector: { kubernetes.io/os: linux }
YAML
  kubectl wait cdi/cdi --for=condition=Available --timeout=600s
}

# --- 5. Catalog -------------------------------------------------------------------------------
install_catalog() {
  log "Catalog (flavors and images)"
  ensure_namespace "$IMAGES_NS" app.kubernetes.io/managed-by=polyopenstack
  apply_repo_file deploy/catalog/flavors/polyopenstack-flavors.yaml
  apply_repo_file deploy/catalog/images/polyopenstack-images.yaml
  log "Waiting for the image imports (several minutes on the first installation)"
  kubectl -n "$IMAGES_NS" wait datavolume --all --for=condition=Ready --timeout=30m
  kubectl -n "$IMAGES_NS" wait datasource --all --for=condition=Ready --timeout=5m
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
  # A release installs the chart of the same version, whose appVersion is the image tag. "main"
  # (development, local chart) runs the images built from main, tagged latest.
  if [ "$POLYOPENSTACK_VERSION" = main ]; then
    case "$POLYOPENSTACK_CHART" in
      oci://*) fail "Version main has no published chart: set POLYOPENSTACK_CHART=<checkout>/deploy/charts/polyopenstack." ;;
    esac
    set -- --set image.tag=latest --set image.pullPolicy=Always
  else
    case "$POLYOPENSTACK_CHART" in
      oci://*) set -- --version "${POLYOPENSTACK_VERSION#v}" ;;
      *) set -- --set image.tag="${POLYOPENSTACK_VERSION#v}" ;;
    esac
  fi
  # Helm installs the CRDs of crds/ once and never upgrades them: apply them on every run, and
  # keep Helm away from them (Helm 4 applies crds/ server-side and conflicts with this apply).
  case "$POLYOPENSTACK_CHART" in
    oci://*) helm show crds "$POLYOPENSTACK_CHART" --version "${POLYOPENSTACK_VERSION#v}" ;;
    *) helm show crds "$POLYOPENSTACK_CHART" ;;
  esac | kubectl apply --server-side --force-conflicts --field-manager=polyopenstack-install -f - >/dev/null
  helm upgrade --install polyopenstack "$POLYOPENSTACK_CHART" "$@" \
    --skip-crds \
    --namespace "$NS" \
    --set image.owner="$POLYOPENSTACK_OWNER" \
    --set imagesNamespace="$IMAGES_NS" \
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
