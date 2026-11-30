#!/usr/bin/env bash
set -euo pipefail

local_refs=$(git for-each-ref --format='%(refname)' refs/heads/feat refs/heads/fix)
remote_refs=$(git ls-remote --heads origin 'refs/heads/feat/*' 'refs/heads/fix/*')
digits=0123456789abcdefghijklmnopqrstuvwxyz

while true; do
  timestamp=$(date +%s)
  id=

  # Convertit le timestamp Unix en base 36.
  while (( timestamp > 0 )); do
    remainder=$((timestamp % 36))
    id="${digits:remainder:1}$id"
    timestamp=$((timestamp / 36))
  done

  if ! grep -qE "/(feat|fix)/$id/" <<< "$local_refs"$'\n'"$remote_refs"; then
    printf '%s\n' "$id"
    exit 0
  fi

  sleep 1
done
