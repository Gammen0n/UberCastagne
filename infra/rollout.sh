#!/usr/bin/env bash
set -euo pipefail
umask 077

project=${COMPOSE_PROJECT_NAME:-ubercastagne}
docker_command=(docker)
if ! docker info >/dev/null 2>&1; then
  docker_command=(sudo -n docker)
fi
if [[ -n "${UBERCASTAGNE_DOCKER_CONFIG:-}" ]]; then
  docker_command+=(--config "$UBERCASTAGNE_DOCKER_CONFIG")
fi
compose=("${docker_command[@]}" compose --project-name "$project"
  --env-file "$APP_ENV_FILE" --env-file "$IMAGE_ENV_FILE"
  -f compose.yaml -f infra/compose.production.yaml)

images=$("${compose[@]}" config --images)
while IFS= read -r image; do
  if [[ ! "$image" =~ @sha256:[0-9a-f]{64}$ ]]; then
    printf 'Image de production sans empreinte OCI : %s\n' "$image" >&2
    exit 1
  fi
done <<< "$images"

"${compose[@]}" up --no-deps --no-build --pull missing --wait --wait-timeout 120 postgres
postgres_id=$("${compose[@]}" ps --quiet postgres)
migration_hash=$("${compose[@]}" config --hash migrate | awk '$1 == "migrate" { print $2 }')
if [[ -z "$migration_hash" ]]; then
  echo "Impossible de lire la configuration du service migrate." >&2
  exit 1
fi
migration_key="$postgres_id $migration_hash"
migration_stamp="$(dirname -- "$APP_ENV_FILE")/.$project-migrations"
if [[ ! -f "$migration_stamp" || $(<"$migration_stamp") != "$migration_key" ]]; then
  "${compose[@]}" up --no-deps --no-build --pull missing --exit-code-from migrate migrate
  printf '%s\n' "$migration_key" > "$migration_stamp.tmp"
  mv -- "$migration_stamp.tmp" "$migration_stamp"
fi

services=$("${compose[@]}" config --services)
application=()
while IFS= read -r service; do
  case "$service" in
    migrate|postgres) ;;
    *) application+=("$service") ;;
  esac
done <<< "$services"

# On the first gateway release, Nginx still owns the public port.
if previous_address=$("${compose[@]}" port front 80 2>/dev/null) &&
  [[ ${previous_address##*:} =~ ^[1-9][0-9]*$ ]]; then
  "${compose[@]}" pull --policy missing gateway front
  "${compose[@]}" up --no-deps --no-build --pull missing --wait --wait-timeout 120 front
fi

"${compose[@]}" up --remove-orphans --no-deps --no-build --pull missing --wait --wait-timeout 180 "${application[@]}"

address=$("${compose[@]}" port gateway 8080)
host=${address%:*}
case "$host" in
  0.0.0.0) host=127.0.0.1 ;;
  ::|\[::\]) host='[::1]' ;;
  \[*\]) ;;
  *:*) host="[$host]" ;;
esac
base_url="http://$host:${address##*:}"
curl -fsS --retry 15 --retry-all-errors --retry-delay 2 --max-time 5 "$base_url/" >/dev/null
curl -fsS --retry 15 --retry-all-errors --retry-delay 2 --max-time 5 "$base_url/api/health" >/dev/null
for resource in fighters venues; do
  curl -fsS --retry 15 --retry-all-errors --retry-delay 2 --max-time 5 "$base_url/api/v1/$resource?limit=1" >/dev/null
done
