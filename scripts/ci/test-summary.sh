#!/usr/bin/env bash
# Markdown table of JUnit results per Gradle module and test task, from build/test-results/*/*.xml.
# CI appends it to the job summary; locally: scripts/ci/test-summary.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
echo "| Module | Task | Tests | Failed | Skipped | Time (s) |"
echo "|---|---|---:|---:|---:|---:|"
for dir in */build/test-results/*/ examples/*/build/test-results/*/; do
  ls "$dir"TEST-*.xml >/dev/null 2>&1 || continue
  module="${dir%%/build/*}"; task="$(basename "$dir")"
  # Each file's root <testsuite tests=".." failures=".." errors=".." skipped=".." time="..">.
  sed -n 's/.*<testsuite [^>]*tests="\([0-9]*\)"[^>]*skipped="\([0-9]*\)"[^>]*failures="\([0-9]*\)"[^>]*errors="\([0-9]*\)"[^>]*time="\([0-9.]*\)".*/\1 \2 \3 \4 \5/p' "$dir"TEST-*.xml |
    awk -v m="$module" -v t="$task" '{n+=$1; s+=$2; f+=$3+$4; sec+=$5} END {printf "| %s | %s | %d | %d | %d | %.0f |\n", m, t, n, f, s, sec}'
done
