#!/usr/bin/env bash
set -euo pipefail

: "${POSTGRES_USER:?POSTGRES_USER must be set}"
: "${SHARD_DBS:?SHARD_DBS must be set}"

MIGRATIONS_DIR="/docker-entrypoint-migrations"

create_database_if_missing() {
  local target_db="$1"
  local exists
  exists="$(psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "postgres" -tAc \
    "SELECT 1 FROM pg_database WHERE datname = '${target_db}'")"
  if [ "$exists" != "1" ]; then
    echo "Creating shard database: ${target_db}"
    psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "postgres" \
      -c "CREATE DATABASE \"${target_db}\" OWNER \"${POSTGRES_USER}\";"
  fi
}

apply_migrations_to_db() {
  local target_db="$1"
  [ -d "$MIGRATIONS_DIR" ] || return 0

  local sql_file
  while IFS= read -r sql_file; do
    [ -n "$sql_file" ] || continue
    echo "Applying migration $(basename "$sql_file") to ${target_db}"
    psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$target_db" -f "$sql_file"
  done < <(find "$MIGRATIONS_DIR" -maxdepth 1 -type f -name "*.sql" | sort)
}

for shard_db in $SHARD_DBS; do
  create_database_if_missing "$shard_db"
  apply_migrations_to_db "$shard_db"
done
