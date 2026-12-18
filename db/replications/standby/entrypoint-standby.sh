#!/usr/bin/env bash
set -euo pipefail

PRIMARY_HOST="${PRIMARY_HOST:-postgres}"
PRIMARY_PORT="${PRIMARY_PORT:-5432}"
REPLICATION_USER="${REPLICATION_USER:-repuser}"
REPLICATION_PASSWORD="${REPLICATION_PASSWORD:-rep_pass}"
REPLICATION_SLOT="${REPLICATION_SLOT:-standby_slot}"
STANDBY_APP_NAME="${STANDBY_APP_NAME:-postgres_sub}"
TARGET_DB="${POSTGRES_DB:-travel_api}"

if [ "$(id -u)" = '0' ]; then
  mkdir -p "$PGDATA" /run/postgresql
  chown -R postgres:postgres "$PGDATA" /run/postgresql
  chmod 0700 "$PGDATA"
  exec gosu postgres /bin/bash "$BASH_SOURCE" "$@"
fi

if [ ! -s "$PGDATA/PG_VERSION" ]; then
  echo "Standby PGDATA is empty; waiting for primary (${PRIMARY_HOST}:${PRIMARY_PORT}/${TARGET_DB})..."
  until pg_isready -h "$PRIMARY_HOST" -p "$PRIMARY_PORT" -U "$REPLICATION_USER" -d "$TARGET_DB" \
    && PGPASSWORD="$REPLICATION_PASSWORD" psql -h "$PRIMARY_HOST" -p "$PRIMARY_PORT" -U "$REPLICATION_USER" -d "$TARGET_DB" -tAc "SELECT 1" | grep -q 1; do
    echo "Primary not ready for base backup yet, sleeping 2s..."
    sleep 2
  done

  echo "Cloning primary cluster via pg_basebackup (slot=${REPLICATION_SLOT}, application_name=${STANDBY_APP_NAME})..."
  rm -rf "${PGDATA:?}"/*
  PGPASSWORD="$REPLICATION_PASSWORD" pg_basebackup \
    -d "host=${PRIMARY_HOST} port=${PRIMARY_PORT} user=${REPLICATION_USER} password=${REPLICATION_PASSWORD} application_name=${STANDBY_APP_NAME}" \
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

exec /usr/local/bin/docker-entrypoint.sh "$@"
