#!/usr/bin/env bash
# Removes what scripts/local/up.sh created: the k3d cluster (and every env in it), the registry and its images,
# and the server's Postgres. `--stop-vm` also stops colima.
set -euo pipefail
export DOCKER_HOST="${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}"
k3d cluster delete tidepool 2>/dev/null || true
k3d registry delete k3d-tidepool-registry 2>/dev/null || true
docker rm -f tidepool-postgres >/dev/null 2>&1 || true
if [ "${1:-}" = "--stop-vm" ]; then colima stop; fi
echo "local Tidepool removed"
