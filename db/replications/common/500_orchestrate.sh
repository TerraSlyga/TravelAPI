#!/usr/bin/env bash
set -euo pipefail

run_sql_dir() {
  local dir="$1"
  [ -d "$dir" ] || return 0

  local entry
  while IFS= read -r entry; do
    [ -n "$entry" ] || continue
    case "$entry" in
      *.sql)
        echo "Applying SQL: $entry"
        psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -f "$entry"
        ;;
      *.sh)
        echo "Running SH: $entry"
        bash "$entry"
        ;;
    esac
  done < <(find "$dir" -maxdepth 1 -type f \( -name "*.sql" -o -name "*.sh" \) | sort)
}

run_sql_dir "/docker-entrypoint-migrations"
run_sql_dir "/docker-entrypoint-replications"
