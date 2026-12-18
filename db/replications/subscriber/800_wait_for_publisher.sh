#!/usr/bin/env bash
set -euo pipefail

TARGET_DB="${POSTGRES_DB:-travel_api}"

echo "Waiting for publisher (postgres:5432/${TARGET_DB}) to be ready..."
until pg_isready -h postgres -p 5432 -U repuser -d "${TARGET_DB}" \
  && PGPASSWORD=rep_pass psql -h postgres -p 5432 -U repuser -d "${TARGET_DB}" -tAc "SELECT 1 FROM pg_publication WHERE pubname = 'tp_pub'" | grep -q 1; do
  echo "Publisher or publication tp_pub not ready yet, sleeping 2s..."
  sleep 2
done
echo "Publisher and publication tp_pub are ready!"
