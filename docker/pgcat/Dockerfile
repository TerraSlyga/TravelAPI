FROM rust:1.81.0-slim-bookworm AS builder

ARG PGCAT_REF=5b03881
RUN apt-get update \
    && apt-get install -y --no-install-recommends build-essential git ca-certificates \
    && rm -rf /var/lib/apt/lists/*

RUN git clone https://github.com/postgresml/pgcat.git /app \
    && git -C /app checkout "${PGCAT_REF}"

WORKDIR /app
COPY patch-readonly-routing.pl /tmp/patch-readonly-routing.pl
# Upstream PgCat routes every BEGIN to the primary. Spring/pgjdbc send "BEGIN READ ONLY" for
# @Transactional(readOnly = true), so this patch routes only READ ONLY transactions to replicas.
RUN perl /tmp/patch-readonly-routing.pl src/query_router.rs \
    && grep -q 'TransactionAccessMode::ReadOnly' src/query_router.rs
RUN cargo build --release

FROM debian:bookworm-slim
RUN apt-get update \
    && apt-get install -y --no-install-recommends postgresql-client bash \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --home-dir /run/pgcat --shell /usr/sbin/nologin pgcat \
    && mkdir -p /run/pgcat /etc/pgcat \
    && chown pgcat:pgcat /run/pgcat

COPY --from=builder /app/target/release/pgcat /usr/bin/pgcat
COPY pgcat.toml.template /etc/pgcat/pgcat.toml.template
COPY entrypoint.sh /usr/local/bin/pgcat-entrypoint.sh
RUN chmod 0755 /usr/local/bin/pgcat-entrypoint.sh

USER pgcat
ENV RUST_LOG=info
STOPSIGNAL SIGINT
ENTRYPOINT ["/usr/local/bin/pgcat-entrypoint.sh"]
