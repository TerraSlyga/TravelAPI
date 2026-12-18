#!/usr/bin/env bash
set -euo pipefail
shopt -u patsub_replacement 2>/dev/null || true

TEMPLATE=/etc/pgcat/pgcat.toml.template
TARGET=/run/pgcat/pgcat.toml

toml_escape() {
  local v="$1"
  v="${v//\\/\\\\}"
  v="${v//\"/\\\"}"
  printf '%s' "$v"
}

content="$(cat "$TEMPLATE")"
for name in POSTGRES_DB POSTGRES_USER POSTGRES_PASSWORD PGCAT_ADMIN_USER PGCAT_ADMIN_PASSWORD; do
  value="${!name:?${name} must be set}"
  content="${content//@@${name}@@/$(toml_escape "$value")}"
done

umask 077
printf '%s\n' "$content" > "$TARGET"
unset POSTGRES_PASSWORD PGCAT_ADMIN_PASSWORD

exec /usr/bin/pgcat "$TARGET"
