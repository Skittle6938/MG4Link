#!/usr/bin/env bash
# Permission-drift gate.
# Fails when a manifest under app/src or carplay/src declares a permission that is not in
# its allowlist. Both MG4Link and MG4Play run as android.uid.system on the head unit, so any
# new permission is a new capability on the car and must be reviewed, not slipped in.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
fail=0

check_module() {
  local src_dir="$1"
  local allowlist="$2"
  local rel_allowlist="${allowlist#"$ROOT/"}"

  [ -d "$src_dir" ] || return 0

  declare -A allow_set=()
  while IFS= read -r p; do
    allow_set["$p"]=1
  done < <(grep -vE '^[[:space:]]*(#|$)' "$allowlist" | tr -d '\r' | sed 's/[[:space:]]*$//')

  while IFS= read -r -d '' manifest; do
    while read -r perm; do
      [ -z "$perm" ] && continue
      if [ -z "${allow_set[$perm]:-}" ]; then
        echo "::error file=${manifest#"$ROOT/"}::Permission not in the allowlist: $perm (add it to $rel_allowlist with a reason after review)"
        fail=1
      fi
    done < <(grep -oE 'android:name="[^"]+"' "$manifest" \
              | sed -E 's/.*"(.*)"/\1/' \
              | grep -E '^[a-z][a-z0-9_]*(\.[A-Za-z0-9_]+)*\.permission\.' || true)
  done < <(find "$src_dir" -name AndroidManifest.xml -print0)
}

check_module "$ROOT/app/src" "$ROOT/.github/security/permission-allowlist.txt"
check_module "$ROOT/carplay/src" "$ROOT/.github/security/carplay-permission-allowlist.txt"

if [ "$fail" -ne 0 ]; then
  echo "Permission-drift gate: at least one permission is not allowlisted."
  exit 1
fi
echo "Permission-drift gate: every declared permission is allowlisted."
