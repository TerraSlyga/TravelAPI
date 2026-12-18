#!/usr/bin/env bash
set -euo pipefail

: "${POSTGRES_DB:?POSTGRES_DB must be set}"
: "${POSTGRES_USER:?POSTGRES_USER must be set}"
: "${REPLICATION_USER:?REPLICATION_USER must be set}"
BACKEND_CIDR="${BACKEND_SUBNET:?BACKEND_SUBNET must be set}"

cat > "${PGDATA}/pg_hba.conf" <<EOF
# Hardened pg_hba.conf: SCRAM-SHA-256 only, no trust, scoped to internal backend subnet
# TYPE  DATABASE        USER                ADDRESS             METHOD
local   all             ${POSTGRES_USER}                        scram-sha-256
host    ${POSTGRES_DB}  ${POSTGRES_USER}    127.0.0.1/32        scram-sha-256
host    ${POSTGRES_DB}  ${POSTGRES_USER}    ${BACKEND_CIDR}     scram-sha-256
host    replication     ${REPLICATION_USER} ${BACKEND_CIDR}     scram-sha-256
EOF

chmod 0600 "${PGDATA}/pg_hba.conf"
