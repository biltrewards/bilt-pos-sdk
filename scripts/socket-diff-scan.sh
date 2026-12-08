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

# Packages the PR adds: resolved name@version pairs present in the head
# pnpm-lock.yaml but not the base branch's. Computed locally — Socket's
# full-scans/diff API hangs indefinitely (0 bytes after 5 min) on these
# scans, so polling it cannot be part of the gate.
added_file=$(mktemp)
python3 - "$BASE_DIR/js/pnpm-lock.yaml" "$HEAD_DIR/pnpm-lock.yaml" >"$added_file" <<'PY'
import sys, yaml

def resolved(path):
    doc = yaml.safe_load(open(path)) or {}
    out = set()
    for key in (doc.get("packages") or {}):
        out.add(key.split("(")[0].lstrip("/"))
    for imp in (doc.get("importers") or {}).values():
        for sec in ("dependencies", "devDependencies", "optionalDependencies"):
            for name, dep in (imp.get(sec) or {}).items():
                out.add("%s@%s" % (name, str(dep.get("version", "")).split("(")[0]))
    return out

added = sorted(resolved(sys.argv[2]) - resolved(sys.argv[1]))
print("\n".join(added))
PY
echo "Packages added by this PR: $(grep -c . "$added_file" || true)"
sed 's/^/  added: /' "$added_file"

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

new_alerts=$(jq --slurpfile added "$added_file" '
  ($added | map(select(. != ""))) as $added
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
