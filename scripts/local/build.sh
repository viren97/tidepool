#!/usr/bin/env bash
# Builds an example service and pushes it to the local registry as <tag> (the local stand-in for its GitHub build).
#   scripts/local/build.sh orders-api pr-42
set -euo pipefail
cd "$(dirname "$0")/../.."
svc="${1:?service, e.g. orders-api}"
tag="${2:-main}"
[ -f "examples/$svc/Dockerfile" ] || { echo "no examples/$svc/Dockerfile" >&2; exit 1; }
export DOCKER_HOST="${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}"
image="localhost:5001/$svc:$tag"
echo "== building $image"
docker build -q -t "$image" "examples/$svc" >/dev/null
docker push -q "$image" >/dev/null
echo "   pushed $image"
