#!/bin/sh
# Runs before nginx starts: the backend URL comes from the env (tide.yaml: API_URL = {{ services.orders-api.url }}),
# so one image works in every env.
set -eu
api="${API_URL:-http://localhost:8080}"
case "$api" in *\"*|*\\*) echo "API_URL must not contain quotes or backslashes" >&2; exit 1;; esac
printf 'window.TIDEPOOL_CONFIG = { apiUrl: "%s" };\n' "$api" > /usr/share/nginx/html/config.js
echo "web: API_URL=$api"
