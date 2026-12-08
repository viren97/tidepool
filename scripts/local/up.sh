#!/usr/bin/env bash
# Local Tidepool (docs/local-dev.md): colima VM → k3d cluster `tidepool` with Traefik on :80 and a registry on
# localhost:5001 → Postgres for the server on localhost:5433 → the example images built and pushed as `main`.
# Safe to run again: each piece is created only when missing. Undo with scripts/local/down.sh.
set -euo pipefail
cd "$(dirname "$0")/../.."

CLUSTER=tidepool
REGISTRY=tidepool-registry   # k3d names the container k3d-tidepool-registry
REGISTRY_PORT=5001
PG=tidepool-postgres

need() { command -v "$1" >/dev/null || { echo "missing $1: brew install $2" >&2; exit 1; }; }
need colima colima; need docker docker; need k3d k3d; need kubectl kubectl

if ! colima status >/dev/null 2>&1; then
  echo "== starting colima (4 CPU, 8 GiB, 60 GB)"
  colima start --cpu 4 --memory 8 --disk 60
fi
export DOCKER_HOST="${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}"

if ! k3d registry list -o json | grep -q "\"k3d-$REGISTRY\""; then
  echo "== creating registry localhost:$REGISTRY_PORT"
  k3d registry create "$REGISTRY" --port "$REGISTRY_PORT"
fi

if ! k3d cluster list -o json | grep -q "\"name\":\"$CLUSTER\""; then
  echo "== creating k3d cluster $CLUSTER (Traefik on localhost:80)"
  k3d cluster create "$CLUSTER" --agents 0 --registry-use "k3d-$REGISTRY:$REGISTRY_PORT" \
    -p "80:80@loadbalancer" --wait
fi
kubectl config use-context "k3d-$CLUSTER" >/dev/null

if [ -z "$(docker ps -aq -f name="^$PG$")" ]; then
  echo "== starting Postgres for the server on localhost:5433"
  docker run -d --name "$PG" -p 5433:5432 -e POSTGRES_USER=tidepool -e POSTGRES_PASSWORD=tidepool -e POSTGRES_DB=tidepool postgres:17-alpine >/dev/null
elif [ -z "$(docker ps -q -f name="^$PG$")" ]; then
  docker start "$PG" >/dev/null
fi

for svc in payments-api orders-api web; do
  scripts/local/build.sh "$svc" main
done

cat <<MSG

Ready. Next:
  scripts/local/server.sh          # Tidepool on http://localhost:8080 (sign in with any name)
  TIDEPOOL_URL=http://localhost:8080 scripts/e2e/smoke.sh web
Envs answer at http://<service>-<namespace>.tide.localhost
MSG
