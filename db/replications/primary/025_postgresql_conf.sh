#!/usr/bin/env bash
set -euo pipefail

cat >> "${PGDATA}/postgresql.conf" <<'EOF'

# --- Security & Operational Hardening ---
password_encryption = 'scram-sha-256'
superuser_reserved_connections = 3
statement_timeout = '60s'
idle_in_transaction_session_timeout = '60s'
tcp_keepalives_idle = 60
tcp_keepalives_interval = 10
tcp_keepalives_count = 5
log_connections = on
log_disconnections = on
log_checkpoints = on
log_lock_waits = on
log_statement = 'ddl'
EOF

chmod 0600 "${PGDATA}/postgresql.conf"
