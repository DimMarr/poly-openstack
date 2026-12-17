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

# --- Poly-OpenStack API (M3). POLYOPENSTACK_API overrides the base URL, e.g.
# http://localhost:8080/api/v1 for an API started with `./mvnw quarkus:dev -pl api`.
# POLYOPENSTACK_ADMIN_PASSWORD overrides the bootstrap password read from the cluster.
API="${POLYOPENSTACK_API:-}"
if [ -z "$API" ]; then
  node_ip="$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}')"
  API="https://$node_ip:30443/api/v1"
fi
COOKIE=polyopenstack_session
# Account names created through the API are unique per run: the API reserves a deleted name for
# 90 days (docs/adr/0006), so a fixed name could not be reused by the next run.
# shellcheck disable=SC2034 # used by the test scripts
RUN_ID="$(od -An -N2 -tu2 /dev/urandom | tr -d ' ')"

# api <session> <METHOD> <path> [JSON body] [extra header]: prints the HTTP status; the body is in
# $E2E_TMP/body. <session> names a cookie jar (one per account), "-" for none.
api() {
  s="$1"; m="$2"; p="$3"; d="${4:-}"; h="${5:-X-E2E: 1}"
  if [ "$s" = - ]; then jar=/dev/null; else jar="$E2E_TMP/$s.jar"; fi
  if [ -n "$d" ]; then
    curl -sk -o "$E2E_TMP/body" -w '%{http_code}' -b "$jar" -c "$jar" -X "$m" -H "$h" \
      -H 'Content-Type: application/json' --data "$d" "$API$p"
  else
    curl -sk -o "$E2E_TMP/body" -w '%{http_code}' -b "$jar" -c "$jar" -X "$m" -H "$h" "$API$p"
  fi
}
# body [jq filter]: the last response body, or one of its fields.
# shellcheck disable=SC2120 # the test scripts pass a filter
body() { if [ $# -eq 0 ]; then cat "$E2E_TMP/body"; else jq -r "$1" "$E2E_TMP/body"; fi; }
# status_is <description> <expected status> <api args...>
status_is() {
  d="$1"; e="$2"; shift 2
  st="$(api "$@")"
  if [ "$st" = "$e" ]; then ok "$d"; else ko "$d: HTTP $st $(head -c 300 "$E2E_TMP/body")"; fi
}
# session_token <session>: the JWT of a session, to call one replica directly (plain HTTP).
session_token() { awk -v c="$COOKIE" '$6 == c { print $7 }' "$E2E_TMP/$1.jar"; }

admin_password() {
  if [ -n "${POLYOPENSTACK_ADMIN_PASSWORD:-}" ]; then echo "$POLYOPENSTACK_ADMIN_PASSWORD"; return; fi
  kubectl -n "$SYSTEM_NS" get secret polyopenstack-bootstrap -o jsonpath='{.data.password}' | base64 -d
}

# api_login <session> <name> <password>
api_login() {
  rm -f "$E2E_TMP/$1.jar"
  st="$(api "$1" POST /auth/login "$(jq -nc --arg u "$2" --arg p "$3" '{username: $u, password: $p}')")"
  [ "$st" = 200 ] || { echo "login $2: HTTP $st $(body)" >&2; return 1; }
}

# api_create_user <name> <role> [quota JSON]: creates the account as admin (session "admin"),
# password "e2e-password-<name>", and waits until the controller made it Ready.
api_create_user() {
  E2E_USERS="$E2E_USERS $1"
  st="$(api admin POST /admin/users "$(jq -nc --arg n "$1" --arg r "$2" --argjson q "${3:-null}" \
    '{name: $n, role: $r, displayName: ("E2E " + $n), password: ("e2e-password-" + $n), quota: $q}')")"
  [ "$st" = 201 ] || { echo "create $1: HTTP $st $(body)" >&2; return 1; }
  wait_ready "$1"
}

# --- VMs (M4)

# wait_vm <session> <vm> <jq condition> [timeout s] [query]: polls GET /vms/<vm> until the condition
# holds on its JSON; prints the last body on timeout.
wait_vm() {
  s="$1"; v="$2"; c="$3"; t="${4:-600}"; q="${5:-}"; end=$(( $(date +%s) + t ))
  while [ "$(date +%s)" -lt "$end" ]; do
    if [ "$(api "$s" GET "/vms/$v$q")" = 200 ] && [ "$(jq -r "$c" "$E2E_TMP/body")" = true ]; then return 0; fi
    sleep 5
  done
  echo "  timeout waiting for $v: $c — $(head -c 400 "$E2E_TMP/body")" >&2; return 1
}

# wait_vm_gone <session> <vm> [timeout s]
wait_vm_gone() {
  end=$(( $(date +%s) + ${3:-180} ))
  while [ "$(date +%s)" -lt "$end" ]; do [ "$(api "$1" GET "/vms/$2")" = 404 ] && return 0; sleep 3; done
  return 1
}

# vm_body <name> <image> <flavor> <public key file>
vm_body() {
  jq -nc --arg n "$1" --arg i "$2" --arg f "$3" --arg k "$(cat "$4")" \
    '{name: $n, image: $i, flavor: $f, sshPublicKey: $k}'
}

# ssh_client <namespace> <private key file>: pod e2e-ssh in the namespace, holding the key (created
# as cluster admin). guest_ssh uses it.
ssh_client() {
  SSH_NS="$1"
  kubectl -n "$SSH_NS" create secret generic e2e-ssh-key --from-file=id="$2" >/dev/null
  kubectl -n "$SSH_NS" apply -f - >/dev/null <<YAML
apiVersion: v1
kind: Pod
metadata: { name: e2e-ssh }
spec:
  automountServiceAccountToken: false
  containers:
    - name: ssh
      image: docker.io/library/alpine:3.23
      command: [sh, -c, "apk add --no-cache openssh-client >/dev/null && cp /key/id /root/id && chmod 600 /root/id && touch /ready && sleep 3600"]
      readinessProbe: { exec: { command: [cat, /ready] }, periodSeconds: 2 }
      volumeMounts: [{ name: key, mountPath: /key }]
  volumes: [{ name: key, secret: { secretName: e2e-ssh-key } }]
YAML
  kubectl -n "$SSH_NS" wait pod/e2e-ssh --for=condition=Ready --timeout=120s >/dev/null
}

# guest_ssh <user> <ip> <command>: runs a command in the guest, retrying while it boots.
guest_ssh() {
  for _ in $(seq 1 36); do
    if out="$(kubectl -n "$SSH_NS" exec e2e-ssh -- ssh -i /root/id -o StrictHostKeyChecking=no \
         -o UserKnownHostsFile=/dev/null -o ConnectTimeout=5 -o BatchMode=yes "$1@$2" "$3" 2>/dev/null)"; then
      echo "$out"; return 0
    fi
    sleep 5
  done
  return 1
}

# --- Containers and volumes (M5)

# wait_for <session> <path> <jq condition> [timeout s]: polls GET <path> until the condition holds.
wait_for() {
  end=$(( $(date +%s) + ${4:-180} ))
  while [ "$(date +%s)" -lt "$end" ]; do
    if [ "$(api "$1" GET "$2")" = 200 ] && [ "$(jq -r "$3" "$E2E_TMP/body")" = true ]; then return 0; fi
    sleep 2
  done
  echo "  timeout waiting for $2: $3 — $(head -c 600 "$E2E_TMP/body")" >&2; return 1
}
# becomes <description> <wait_for args...>
becomes() { d="$1"; shift; if wait_for "$@"; then ok "$d"; else ko "$d"; fi; }

# --- Network (M6)

# probe_pod <namespace>: pod e2e-probe (busybox), created as cluster admin. probe runs commands in it.
probe_pod() {
  kubectl -n "$1" run e2e-probe --image=docker.io/library/busybox:1.37 --restart=Never --command -- sleep 3600 >/dev/null
  kubectl -n "$1" wait pod/e2e-probe --for=condition=Ready --timeout=120s >/dev/null
}
# http_from <namespace> <host:port>, ssh_banner_from <namespace> <host> <port>: succeed if the server answers.
http_from() { kubectl -n "$1" exec e2e-probe -- wget -qO /dev/null -T 4 "http://$2/"; }
ssh_banner_from() { kubectl -n "$1" exec e2e-probe -- sh -c "nc -w 4 $2 $3 </dev/null | head -n 1 | grep -q ^SSH-"; }

# reaches <description> <command...>: succeeds within 60 s (a policy or a NodePort takes a few seconds).
reaches() {
  d="$1"; shift; end=$(( $(date +%s) + 60 ))
  while [ "$(date +%s)" -lt "$end" ]; do
    if "$@" >/dev/null 2>&1; then ok "$d"; return; fi
    sleep 2
  done
  ko "$d: no answer"
}
# blocked <description> <command...>: fails twice in a row within 30 s, so that the policy has time to apply.
# Only meaningful next to a check that the same probe reaches the same server from somewhere else.
blocked() {
  d="$1"; shift; end=$(( $(date +%s) + 30 )); failures=0
  while [ "$(date +%s)" -lt "$end" ]; do
    if "$@" >/dev/null 2>&1; then failures=0; else failures=$((failures + 1)); fi
    if [ "$failures" -eq 2 ]; then ok "$d"; return; fi
    sleep 2
  done
  ko "$d: it answers"
}
