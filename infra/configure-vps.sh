#!/usr/bin/env bash
set -euo pipefail
umask 077

release_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
deploy_dir="$HOME/.local/share/ubercastagne"
state_dir="$deploy_dir/terraform"
terraform_dir="$release_dir/infra/terraform"

# shellcheck disable=SC1091
source /etc/os-release
if [[ "$ID" != debian || -z "${VERSION_CODENAME:-}" ]]; then
  echo "Ce déploiement nécessite Debian." >&2
  exit 1
fi

as_root() {
  if (( EUID == 0 )); then
    "$@"
  else
    sudo -n "$@"
  fi
}

if ! command -v curl >/dev/null || ! command -v openssl >/dev/null || ! command -v python3 >/dev/null; then
  as_root apt-get update
  as_root env DEBIAN_FRONTEND=noninteractive apt-get install -y ca-certificates curl openssl python3
fi

if ! as_root docker compose version >/dev/null 2>&1; then
  as_root install -m 0755 -d /etc/apt/keyrings
  curl -fsSL https://download.docker.com/linux/debian/gpg | as_root tee /etc/apt/keyrings/docker.asc >/dev/null
  as_root chmod a+r /etc/apt/keyrings/docker.asc
  architecture=$(dpkg --print-architecture)
  printf 'deb [arch=%s signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/debian %s stable\n' \
    "$architecture" "$VERSION_CODENAME" | as_root tee /etc/apt/sources.list.d/ubercastagne-docker.list >/dev/null
  as_root apt-get update
  as_root env DEBIAN_FRONTEND=noninteractive apt-get install -y docker-ce docker-ce-cli containerd.io \
    docker-buildx-plugin docker-compose-plugin
fi
as_root systemctl enable --now docker

mkdir -p "$state_dir"
(
  flock -x 9
  if [[ ! -f "$deploy_dir/.env" ]]; then
    for database in POSTGRES ORDERS_DB CATALOGUE_DB VENUES_DB PAYMENT_DB; do
      printf '%s_PASSWORD=%s\n' "$database" "$(openssl rand -hex 32)"
    done > "$deploy_dir/.env.tmp"
    mv -- "$deploy_dir/.env.tmp" "$deploy_dir/.env"
  fi

  export TF_IN_AUTOMATION=true
  export UBERCASTAGNE_TOOLS_DIR="$deploy_dir/tools"
  export TF_VAR_release_dir="$release_dir"
  export TF_VAR_env_file="$deploy_dir/.env"
  export TF_VAR_image_env_file="$release_dir/images.env"
  plan_file=$(mktemp "$state_dir/deploy.XXXXXXXX.tfplan")
  trap 'rm -f -- "$plan_file"' EXIT
  terraform=("$release_dir/scripts/terraform" "-chdir=$terraform_dir")
  "${terraform[@]}" init -input=false -backend-config="path=$state_dir/terraform.tfstate"
  "${terraform[@]}" validate
  "${terraform[@]}" plan -input=false -out="$plan_file"
  "${terraform[@]}" apply -input=false "$plan_file"
) 9>"$deploy_dir/deploy.lock"
