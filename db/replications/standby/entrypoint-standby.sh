#!/usr/bin/env bash
set -euo pipefail

PRIMARY_HOST="${PRIMARY_HOST:?PRIMARY_HOST must be set}"
PRIMARY_PORT="${PRIMARY_PORT:-5432}"
: "${REPLICATION_USER:?REPLICATION_USER must be set}"
: "${REPLICATION_PASSWORD:?REPLICATION_PASSWORD must be set}"
REPLICATION_SLOT="${REPLICATION_SLOT:?REPLICATION_SLOT must be set}"
STANDBY_APP_NAME="${STANDBY_APP_NAME:-postgres_sub}"

if [ "$(id -u)" = '0' ]; then
  mkdir -p "$PGDATA" /run/postgresql
  chown -R postgres:postgres "$PGDATA" /run/postgresql
  chmod 0700 "$PGDATA"
  exec gosu postgres /bin/bash "$BASH_SOURCE" "$@"
fi

PGPASS_FILE="/var/lib/postgresql/.pgpass"
cat > "$PGPASS_FILE" <<EOF
${PRIMARY_HOST}:${PRIMARY_PORT}:replication:${REPLICATION_USER}:${REPLICATION_PASSWORD}
${PRIMARY_HOST}:${PRIMARY_PORT}:postgres:${REPLICATION_USER}:${REPLICATION_PASSWORD}
EOF
chmod 0600 "$PGPASS_FILE"
export PGPASSFILE="$PGPASS_FILE"

if [ ! -s "$PGDATA/PG_VERSION" ]; then
  echo "Standby PGDATA is empty; waiting for primary (${PRIMARY_HOST}:${PRIMARY_PORT})..."
  until pg_isready -h "$PRIMARY_HOST" -p "$PRIMARY_PORT" \
    && psql "host=${PRIMARY_HOST} port=${PRIMARY_PORT} user=${REPLICATION_USER} dbname=postgres replication=1 passfile=${PGPASS_FILE}" -c "IDENTIFY_SYSTEM;" >/dev/null 2>&1; do
    echo "Primary not ready for replication yet, sleeping 2s..."
    sleep 2
  done

  echo "Cloning primary cluster via pg_basebackup (slot=${REPLICATION_SLOT}, application_name=${STANDBY_APP_NAME})..."
  rm -rf "${PGDATA:?}"/*
  pg_basebackup \
    -d "host=${PRIMARY_HOST} port=${PRIMARY_PORT} user=${REPLICATION_USER} passfile=${PGPASS_FILE} application_name=${STANDBY_APP_NAME}" \
    -D "$PGDATA" \
    -Fp \
    -Xs \
    -P \
    -R \
    -S "$REPLICATION_SLOT" \
    -c fast
  chmod 0700 "$PGDATA"
  echo "Physical base backup complete; standby.signal and primary_conninfo configured."
fi

unset REPLICATION_PASSWORD

CONTAINER_IP="$(hostname -i | awk '{print $1}')"
if [ "${1:-}" = 'postgres' ] && [ -n "$CONTAINER_IP" ]; then
  set -- "$@" -c "listen_addresses=127.0.0.1,${CONTAINER_IP}"
fi

exec /usr/local/bin/docker-entrypoint.sh "$@"
