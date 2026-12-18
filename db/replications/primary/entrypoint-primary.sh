#!/usr/bin/env bash
set -euo pipefail

if [ ! -s "${PGDATA}/PG_VERSION" ]; then
  export PGOPTIONS="-c synchronous_commit=local"
fi

exec /usr/local/bin/docker-entrypoint.sh "$@"
