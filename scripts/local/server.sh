#!/usr/bin/env bash
# Runs the Tidepool server from source against the local setup (scripts/local/up.sh first).
set -euo pipefail
cd "$(dirname "$0")/../.."
kubectl config use-context k3d-tidepool >/dev/null
exec ./gradlew :server:bootRun --args='--spring.profiles.active=local'
