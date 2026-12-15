# Helpers shared by the acceptance tests (sourced, POSIX sh). Needs a cluster-admin kubeconfig
# and an installed Poly-OpenStack. Accounts are prefixed e2e- and deleted on exit.
# shellcheck shell=sh

SYSTEM_NS=polyopenstack-system
E2E_TMP="$(mktemp -d)"
E2E_USERS=""
passed=0; failed=0

ok() { passed=$((passed + 1)); echo "  ok   $*"; }
ko() { failed=$((failed + 1)); echo "  FAIL $*"; }

# check <description> <command...>: the command must succeed.
check() { d="$1"; shift; if "$@" >/dev/null 2>&1; then ok "$d"; else ko "$d"; fi; }
# refuse <description> <pattern> <command...>: the command must fail with output matching pattern.
refuse() {
  d="$1"; p="$2"; shift 2
  if out="$("$@" 2>&1)"; then ko "$d: accepted"; return; fi
  if printf '%s' "$out" | grep -qiE "$p"; then ok "$d"; else ko "$d: $out"; fi
}
# equals <description> <expected> <actual>
equals() { if [ "$2" = "$3" ]; then ok "$1"; else ko "$1: expected '$2', got '$3'"; fi; }

# create_user <name> <role> [quota JSON]: creates the PolyUser and waits until it is Ready.
create_user() {
  E2E_USERS="$E2E_USERS $1"
  quota="${3:-}"; [ -n "$quota" ] || quota='{}'
  kubectl apply -f - >/dev/null <<YAML
apiVersion: polyopenstack.polytech.fr/v1
kind: PolyUser
metadata: { name: $1 }
spec:
  displayName: E2E $1
  role: $2
  quota: $quota
YAML
  wait_ready "$1"
}

wait_ready() {
  kubectl wait polyuser "$1" --for=jsonpath='{.status.phase}'=Ready --timeout=90s >/dev/null || {
    kubectl get polyuser "$1" -o yaml; return 1; }
}

# kubeconfig_of <name>: writes the account's kubeconfig into a file and prints its path.
kubeconfig_of() {
  ns="$(kubectl get polyuser "$1" -o jsonpath='{.status.namespace}')"
  secret="$(kubectl get polyuser "$1" -o jsonpath='{.status.kubeconfigSecret}')"
  f="$E2E_TMP/$1.kubeconfig"
  kubectl -n "${ns:-$SYSTEM_NS}" get secret "$secret" -o jsonpath='{.data.kubeconfig}' | base64 -d > "$f"
  echo "$f"
}

# as <name> <kubectl args...>: runs kubectl with the account's own kubeconfig.
as() { u="$1"; shift; kubectl --kubeconfig "$E2E_TMP/$u.kubeconfig" "$@"; }

delete_users() {
  # shellcheck disable=SC2086
  [ -n "$E2E_USERS" ] && kubectl delete polyuser $E2E_USERS --ignore-not-found --wait=true --timeout=120s >/dev/null 2>&1
  rm -rf "$E2E_TMP"
}

finish() {
  echo "passed=$passed failed=$failed"
  [ "$failed" -eq 0 ]
}
