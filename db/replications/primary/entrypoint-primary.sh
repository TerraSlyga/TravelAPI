#!/usr/bin/env bash
set -euo pipefail

if [ ! -s "${PGDATA}/PG_VERSION" ]; then
  export PGOPTIONS="-c synchronous_commit=local"
else
  unset REPLICATION_PASSWORD
fi

CONTAINER_IP="$(hostname -i | awk '{print $1}')"
if [ "${1:-}" = 'postgres' ] && [ -n "$CONTAINER_IP" ]; then
  set -- "$@" -c "listen_addresses=127.0.0.1,${CONTAINER_IP}"
fi

exec /usr/local/bin/docker-entrypoint.sh "$@"
