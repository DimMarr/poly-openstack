#!/bin/sh
# Acceptance tests (docs/ARCHITECTURE.md, section 14). Runs against the cluster of the current
# kubeconfig, which must be cluster-admin. Usage: tests/e2e/run.sh [T1 T2 ...]
set -eu
cd "$(dirname "$0")"

tests="${*:-$(ls t[0-9]*.sh 2>/dev/null | sed 's/\.sh$//' | tr 'a-z' 'A-Z' | sort -V)}"
passed=0; failed=0
for t in $tests; do
  f="$(echo "$t" | tr 'A-Z' 'a-z').sh"
  [ -f "$f" ] || { echo "SKIP $t (not written yet)"; continue; }
  if sh "$f"; then echo "PASS $t"; passed=$((passed + 1)); else echo "FAIL $t"; failed=$((failed + 1)); fi
done
echo "passed=$passed failed=$failed"
[ "$failed" -eq 0 ]
