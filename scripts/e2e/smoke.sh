#!/usr/bin/env bash
# End-to-end smoke test against a running Tidepool (docs/e2e-test-plan.md): create an env through the API, wait for
# READY, check its URL answers, refresh, extend, delete, and check the namespace is gone.
#
#   TIDEPOOL_URL=http://localhost:8080 scripts/e2e/smoke.sh [service[:tag]]
#
# The server must trust the X-Tidepool-User header (tidepool.auth.trust-user-header=true: test installs only).
# Needs curl, jq and kubectl pointed at the env cluster. Exit code 0 means every step passed.
set -euo pipefail

URL="${TIDEPOOL_URL:?set TIDEPOOL_URL, e.g. http://localhost:8080}"
SERVICE="${1:-web}"
USER_NAME="${E2E_USER:-e2e}"
NS="${E2E_NAMESPACE:-e2e-$(date +%H%M%S)}"
READY_TIMEOUT="${E2E_READY_TIMEOUT:-1200}"   # seconds; first builds and image pulls are slow
CURL_OPTS=(${E2E_CURL_OPTS:-})               # e.g. -k for a self-signed local certificate

step() { printf '\n== %s\n' "$*"; }
fail() { printf 'FAILED: %s\n' "$*" >&2; exit 1; }
api() { # method path [json]
  local args=(-sS -X "$1" -H "X-Tidepool-User: $USER_NAME" -H 'Content-Type: application/json' -w '\n%{http_code}')
  if [ $# -ge 3 ]; then args+=(--data "$3"); fi
  curl "${args[@]}" "$URL/api/v1/envs$2"
}
expect() { # wanted-status response
  local code="${2##*$'\n'}"; [ "$code" = "$1" ] || fail "HTTP $code (wanted $1): ${2%$'\n'*}"
  printf '%s' "${2%$'\n'*}"
}
status() { api GET "/$NS" | sed '$d' | jq -r '.status + " " + (.statusDetail // "")'; }
wait_for() { # wanted-status timeout
  local deadline=$((SECONDS + $2)) s
  while [ $SECONDS -lt $deadline ]; do
    s="$(status)"; printf '  %s\n' "$s"
    case "$s" in "$1"*) return 0;; FAILED*) fail "$NS failed: $s";; esac
    sleep 10
  done
  fail "$NS not $1 after $2 s (last: $s)"
}

step "create $NS with $SERVICE"
# Built with printf: inline {…,…} JSON inside $( ) gets brace-expanded by macOS's bash 3.2.
svc_name="${SERVICE%%:*}"
if [[ $SERVICE == *:* ]]; then tag_json="$(printf ',"tag":"%s"' "${SERVICE#*:}")"; else tag_json=""; fi
body="$(printf '{"services":[{"name":"%s"%s}],"name":"%s","ttl":"2h"}' "$svc_name" "$tag_json" "$NS")"
expect 202 "$(api POST "" "$body")" >/dev/null
trap 'echo "(cleaning up $NS)"; api DELETE "/$NS" >/dev/null 2>&1 || true' EXIT

step "wait for READY (up to $READY_TIMEOUT s)"
wait_for READY "$READY_TIMEOUT"

step "URLs answer"
urls="$(api GET "/$NS" | sed '$d' | jq -r '.urls[]')"
[ -n "$urls" ] || fail "no URLs (is $SERVICE exposed?)"
# Any answer from the app counts (an API may have no page at /); Traefik's own 404 or a 502–504 means no route
# or no healthy pod behind it.
for u in $urls; do
  res="$(curl -sS ${CURL_OPTS[@]+"${CURL_OPTS[@]}"} -w '\n%{http_code}' --max-time 20 "$u" || printf '\n000')"
  code="${res##*$'\n'}"
  printf '  %s -> %s\n' "$u" "$code"
  case "$code" in 000|502|503|504) fail "$u answered $code";; esac
  if [ "$code" = 404 ] && [[ $res == "404 page not found"* ]]; then fail "$u: no route (Traefik 404)"; fi
done

step "namespace and pods"
kubectl get namespace "$NS" >/dev/null || fail "namespace $NS missing"
kubectl -n "$NS" get pods

step "refresh"
empty_body='{}'
expect 202 "$(api POST "/$NS/refresh" "$empty_body")" >/dev/null
sleep 5
wait_for READY 600

step "extend"
extend_body='{"ttl":"1h"}'
expect 202 "$(api POST "/$NS/extend" "$extend_body")" >/dev/null

step "delete"
expect 202 "$(api DELETE "/$NS")" >/dev/null
trap - EXIT
deadline=$((SECONDS + 300))
while kubectl get namespace "$NS" >/dev/null 2>&1; do
  [ $SECONDS -lt $deadline ] || fail "namespace $NS still there after 300 s"
  sleep 5
done
code="$(api GET "/$NS" | tail -n1)"
[ "$code" = 404 ] || fail "GET after delete answered $code"

printf '\nPASSED: %s create → READY → URLs → refresh → extend → delete\n' "$NS"
