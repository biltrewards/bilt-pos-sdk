#!/usr/bin/env bash
# PR-time Socket gate: create a full scan of the PR head and of the base
# branch, then fail only on block-level alerts that belong to packages the
# diff says the PR added. Baseline alerts on main do not block the PR; the
# signed release gate in npm-release-scan.sh still scans the full set.
set -euo pipefail

SOCKET=${1:?'usage: socket-diff-scan.sh <socket-cli> <head-dir> <base-root> <pr-number> <head-ref> <base-ref>'}
HEAD_DIR=${2:?}
BASE_DIR=${3:?}
PR_NUMBER=${4:?}
HEAD_REF=${5:?}
BASE_REF=${6:?}
ORG=biltrewards-t7zar
REPO=bilt-pos-sdk

create_scan() { # root target branch extra-args... -> prints scan id
  local root=$1 target=$2 branch=$3; shift 3
  local out id
  out=$("$SOCKET" scan create "$target" --cwd "$root" --repo "$REPO" --org "$ORG" --json \
    --branch "$branch" "$@")
  id=$(jq -r '.data.id // empty' <<<"$out")
  if [ -z "$id" ]; then
    echo "$out" | head -c 2000
    echo "::error::Socket scan creation failed for $branch" >&2
    exit 1
  fi
  jq -r '"Socket scan \(.data.id): \(.data.html_report_url // "no report URL")"' <<<"$out"
  echo "$id"
}

head_id=$(create_scan . "$HEAD_DIR" "$HEAD_REF" --pull-request "$PR_NUMBER" | tail -n1)
echo "Head scan: $head_id"
base_id=$(create_scan "$BASE_DIR" js "$BASE_REF" | tail -n1)
echo "Base scan: $base_id"

# The diff report is computed server-side; poll until it contains the before/after data.
diff_out=''
for _ in $(seq 1 30); do
  diff_out=$("$SOCKET" scan diff "$base_id" "$head_id" --org "$ORG" --json || true)
  if jq -e '.data.before' <<<"$diff_out" >/dev/null 2>&1; then break; fi
  sleep 10
done
if ! jq -e '.data.before' <<<"$diff_out" >/dev/null 2>&1; then
  echo "$diff_out" | head -c 2000
  echo "::error::Socket diff between $base_id and $head_id did not complete"
  exit 1
fi
jq -r '.data | "Diff report: \(.diff_report_url // "no URL") — added: \(.artifacts.added | length), removed: \(.artifacts.removed | length)"' <<<"$diff_out"
jq -r '.data.artifacts.added[]? | "  added: \(.name)@\(.version)"' <<<"$diff_out"

# Block-level alerts on the head scan, reduced to pkg@version. The report
# nests alerts under .data.alerts as {ecosystem: {package: {version: ...}}};
# fail closed if the report or the parse fails.
report_out=$("$SOCKET" scan report "$head_id" --org "$ORG" --report-level error --json || true)
echo "$report_out" > "${RUNNER_TEMP:-/tmp}/socket-report-${head_id}.json"
if ! jq -e 'select(.ok and (.data | type == "object"))' <<<"$report_out" >/dev/null 2>&1; then
  echo "$report_out" | head -c 2000
  echo "::error::Socket report for $head_id was unusable"
  exit 1
fi

new_alerts=$(jq --slurpfile diff <(echo "$diff_out") '
  ($diff[0].data.artifacts.added // [] | map("\(.name)@\(.version)")) as $added
  | (.data.alerts // {}) | to_entries[] | .key as $eco | .value
  | to_entries[] | .key as $pkg | .value
  | to_entries[] | "\($pkg)@\(.key)" as $ref
  | select($added | index($ref))
  | $ref' <<<"$report_out") || {
  echo "::error::Could not parse the Socket report for $head_id"
  exit 1
}

if [ -n "$new_alerts" ]; then
  echo "::error::Block-level Socket alerts on packages added by this PR:"
  echo "$new_alerts"
  echo "Full report: https://socket.dev/dashboard/org/$ORG/sbom/$head_id"
  exit 1
fi
echo "No block-level alerts on packages added by this PR."
