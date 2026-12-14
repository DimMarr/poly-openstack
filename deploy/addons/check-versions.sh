#!/bin/sh
# Fails if the pinned versions in the header of install.sh differ from deploy/addons/versions.env.
# Run by the CI; usage: deploy/addons/check-versions.sh
set -eu
root="$(cd "$(dirname "$0")/../.." && pwd)"
status=0
while IFS='=' read -r name value; do
  case "$name" in ''|'#'*) continue ;; esac
  if ! grep -qx "${name}=${value}" "$root/install.sh"; then
    echo "install.sh: expected ${name}=${value} (deploy/addons/versions.env)" >&2
    status=1
  fi
done < "$root/deploy/addons/versions.env"
[ "$status" -eq 0 ] && echo "install.sh versions match deploy/addons/versions.env"
exit "$status"
