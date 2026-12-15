#!/bin/sh
# T2 (R4): with her own kubeconfig, alice cannot read bob's namespace; Kubernetes refuses.
set -eu
cd "$(dirname "$0")"
. ./lib.sh
trap delete_users EXIT

create_user e2e-alice user
create_user e2e-bob user
kubeconfig_of e2e-alice >/dev/null

check "alice lists pods in user-e2e-alice" as e2e-alice -n user-e2e-alice get pods
refuse "alice lists pods in user-e2e-bob" 'forbidden' as e2e-alice -n user-e2e-bob get pods
refuse "alice reads secrets of user-e2e-bob" 'forbidden' as e2e-alice -n user-e2e-bob get secrets
refuse "alice creates a pod in user-e2e-bob" 'forbidden' as e2e-alice -n user-e2e-bob run x --image=busybox
refuse "alice lists pods of all namespaces" 'forbidden' as e2e-alice get pods -A
refuse "alice lists namespaces" 'forbidden' as e2e-alice get namespaces
refuse "alice reads PolyUsers" 'forbidden' as e2e-alice get polyusers

finish
