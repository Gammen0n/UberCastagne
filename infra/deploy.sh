#!/usr/bin/env bash
set -euo pipefail

: "${VPS_HOST:?Renseigner la variable VPS_HOST dans l’environnement GitHub production}"
: "${VPS_USER:?Renseigner la variable VPS_USER dans l’environnement GitHub production}"
: "${VPS_SSH_PRIVATE_KEY:?Renseigner le secret VPS_SSH_PRIVATE_KEY}"
: "${VPS_KNOWN_HOSTS:?Renseigner le secret VPS_KNOWN_HOSTS avec la clé hôte vérifiée du VPS}"
: "${GHCR_TOKEN:?Le workflow doit fournir un jeton avec packages: read}"
: "${GITHUB_ACTOR:?Le workflow doit fournir le nom du compte GitHub}"
: "${UBERCASTAGNE_IMAGES:?Le workflow doit fournir les images OCI de la livraison}"

commit=$(git rev-parse HEAD)
ssh_dir=$(mktemp -d)
trap 'rm -rf -- "$ssh_dir"' EXIT
umask 077
printf '%s\n' "$VPS_SSH_PRIVATE_KEY" > "$ssh_dir/key"
printf '%s\n' "$VPS_KNOWN_HOSTS" > "$ssh_dir/known_hosts"
unset VPS_SSH_PRIVATE_KEY VPS_KNOWN_HOSTS

transfer="$ssh_dir/transfer"
mkdir -p "$transfer/docker"
printf '%s\n' "$UBERCASTAGNE_IMAGES" > "$transfer/images.env"
printf '%s:%s' "$GITHUB_ACTOR" "$GHCR_TOKEN" | base64 -w0 \
  | jq -Rs '{auths: {"ghcr.io": {auth: .}}}' > "$transfer/docker/config.json"
unset GHCR_TOKEN
git archive "$commit" > "$transfer/project.tar"

ssh_options=(
  -i "$ssh_dir/key"
  -o BatchMode=yes
  -o IdentitiesOnly=yes
  -o StrictHostKeyChecking=yes
  -o "UserKnownHostsFile=$ssh_dir/known_hosts"
  -o ConnectTimeout=15
  -o ServerAliveInterval=15
  -o ServerAliveCountMax=40
)
release="\$HOME/.local/share/ubercastagne/releases/$commit"

tar -C "$transfer" -cf - project.tar images.env docker/config.json \
  | ssh "${ssh_options[@]}" -- "$VPS_USER@$VPS_HOST" "
  set -eu
  umask 077
  bundle=\$(mktemp -d)
  trap 'rm -rf -- \"\$bundle\"' EXIT
  tar -xf - -C \"\$bundle\"
  mkdir -p \"$release\"
  tar -xf \"\$bundle/project.tar\" -C \"$release\"
  cp -- \"\$bundle/images.env\" \"$release/images.env\"
  UBERCASTAGNE_DOCKER_CONFIG=\"\$bundle/docker\" bash \"$release/infra/configure-vps.sh\"
"
