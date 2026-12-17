#!/bin/sh
# T3 (R4): logged in to the API as alice, a request forged towards bob's namespace is refused by
# Kubernetes itself (the API impersonates alice and passes the namespace through), whatever
# impersonation headers the client adds.
set -eu
cd "$(dirname "$0")"
. ./lib.sh
trap delete_users EXIT

A="e2e-alice-$RUN_ID"
B="e2e-bob-$RUN_ID"

api_login admin admin "$(admin_password)"
api_create_user "$A" user
api_create_user "$B" user
api_login alice "$A" "e2e-password-$A"

echo "== Own namespace"
status_is "alice lists her pods" 200 alice GET /pods
status_is "alice reads her quota" 200 alice GET /me/quota

echo "== Forged namespace"
forbidden_by_kubernetes() { # description path [extra header]
  st="$(api alice GET "$2" "" "${3:-X-E2E: 1}")"
  if [ "$st" != 403 ]; then ko "$1: HTTP $st $(body)"; return; fi
  if [ "$(body .details.source)" != kubernetes ]; then ko "$1: refused by the API, not Kubernetes: $(body)"; return; fi
  case "$(body .details.kubernetesMessage)" in
    *"\"polyopenstack:$A\""*) ok "$1 (Kubernetes: $(body .details.kubernetesMessage | cut -c1-90)…)" ;;
    *) ko "$1: Kubernetes refused another identity: $(body .details.kubernetesMessage)" ;;
  esac
}
forbidden_by_kubernetes "alice lists pods in user-$B" "/pods?namespace=user-$B"
forbidden_by_kubernetes "alice reads the quota of user-$B" "/me/quota?namespace=user-$B"
forbidden_by_kubernetes "alice lists pods in kube-system" "/pods?namespace=kube-system"
forbidden_by_kubernetes "an Impersonate-User header is ignored" "/pods?namespace=user-$B" "Impersonate-User: polyopenstack:$B"
forbidden_by_kubernetes "an Impersonate-Group header is ignored" "/pods?namespace=user-$B" "Impersonate-Group: system:masters"

echo "== Admin endpoints"
status_is "alice cannot list accounts" 403 alice GET /admin/users
status_is "admin lists pods in user-$B (R7)" 200 admin GET "/pods?namespace=user-$B"

finish
