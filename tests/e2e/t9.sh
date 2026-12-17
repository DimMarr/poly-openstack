#!/bin/sh
# T9 (R9, R10, R14): a Deployment through the API: create, scale 1 to 3, change the image, delete.
# Its pods show state, address and node; what does not fit the quota is refused or reported.
set -eu
cd "$(dirname "$0")"
. ./lib.sh
trap delete_users EXIT

A="e2e-alice-$RUN_ID"
NS="user-$A"
V1=docker.io/library/nginx:1.29-alpine
V2=docker.io/library/httpd:2.4-alpine

api_login admin admin "$(admin_password)"
api_create_user "$A" user '{"pods": 5, "memory": "512Mi"}'
api_login alice "$A" "e2e-password-$A"

echo "== Deployment"
status_is "create web" 201 alice POST /workloads "$(jq -nc --arg i "$V1" \
  '{name: "web", kind: "Deployment", image: $i, ports: [{port: 80}], env: {MODE: "one"}, cpu: "50m", memory: "64Mi"}')"
becomes "web is running" alice /workloads/web '.status == "Running" and .readyReplicas == 1'
equals "its pod has no ServiceAccount token" false \
  "$(kubectl -n "$NS" get pod -l polyopenstack.polytech.fr/workload=web -o jsonpath='{.items[0].spec.automountServiceAccountToken}')"

status_is "scale to 3" 200 alice POST /workloads/web/scale '{"replicas": 3}'
becomes "3 replicas with IP and node" alice /workloads/web \
  '.status == "Running" and .readyReplicas == 3 and (.pods | length == 3 and all(.ip != null and .node != null))'
equals "GET /pods lists them" 3 "$(api alice GET /pods >/dev/null; body '[.[] | select(.workload == "web" and .phase == "Running" and .ip != null)] | length')"

st="$(api alice POST /workloads/web/scale '{"replicas": 9}')"
equals "9 replicas do not fit the quota" "409 QUOTA_EXCEEDED preflight" "$st $(body .code) $(body .details.source)"
echo "       $(body .message)"
equals "still 3 replicas" 3 "$(kubectl -n "$NS" get deployment web -o jsonpath='{.spec.replicas}')"

status_is "change image and environment" 200 alice PATCH /workloads/web \
  "$(jq -nc --arg i "$V2" '{image: $i, env: {MODE: "two"}}')"
becomes "updated" alice /workloads/web '.status == "Running" and .readyReplicas == 3 and (.pods | length == 3)' 300
equals "every pod runs the new image" "$V2 $V2 $V2" \
  "$(kubectl -n "$NS" get pod -l polyopenstack.polytech.fr/workload=web -o jsonpath='{.items[*].spec.containers[0].image}')"
equals "new environment" two "$(body .env.MODE)"

echo "== Problems"
# Scaled with kubectl: no pre-flight, the quota refuses the pods after the Deployment was accepted.
kubectl -n "$NS" scale deployment web --replicas=8 >/dev/null
becomes "quota refusal of the pods reported" alice /workloads/web '.problem.code == "QUOTA_EXCEEDED"'
echo "       $(body .problem.message)"
status_is "scale down to 1" 200 alice POST /workloads/web/scale '{"replicas": 1}'
becomes "no problem left" alice /workloads/web '.status == "Running" and .problem == null and (.pods | length == 1)'
status_is "a workload with an unknown image" 201 alice POST /workloads \
  '{"name": "typo", "kind": "Deployment", "image": "docker.io/library/nginx:no-such-tag", "memory": "32Mi"}'
becomes "image problem reported" alice /workloads/typo '.problem.code == "ErrImagePull" or .problem.code == "ImagePullBackOff"'
status_is "delete it" 204 alice DELETE /workloads/typo

echo "== Single pod"
status_is "create" 201 alice POST /workloads "$(jq -nc --arg i "$V1" '{name: "one", kind: "Pod", image: $i, memory: "32Mi"}')"
becomes "running with IP and node" alice /workloads/one '.status == "Running" and .readyReplicas == 1 and .pods[0].ip != null and .pods[0].node != null'
status_is "a pod cannot be scaled" 409 alice POST /workloads/one/scale '{"replicas": 2}'
status_is "its memory changes (recreated)" 200 alice PATCH /workloads/one '{"memory": "48Mi"}'
becomes "running again" alice /workloads/one '.status == "Running" and .memory == "48Mi"'

echo "== Delete"
status_is "delete web" 204 alice DELETE /workloads/web
status_is "delete one" 204 alice DELETE /workloads/one
becomes "nothing left" alice /workloads 'length == 0'
becomes "no pod left" alice /pods 'length == 0'

finish
