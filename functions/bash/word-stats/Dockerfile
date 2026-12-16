# Build a self-contained image: watchdog + bash handler.
#
# Build from repo root:
#   docker build -f functions/bash/word-stats/Dockerfile -t nanofaas/bash-word-stats:dev .
#

FROM docker.io/library/rust:1.100-alpine AS watchdog-builder
RUN apk add --no-cache musl-dev
WORKDIR /build/watchdog
COPY runtimes/watchdog/Cargo.toml runtimes/watchdog/Cargo.lock* ./
COPY runtimes/watchdog/src ./src
RUN cargo build --release && cp target/release/nanofaas-watchdog /watchdog

FROM docker.io/library/alpine:3.24
# GNU awk provides Unicode lowercase conversion in the C.UTF-8 locale.
RUN apk add --no-cache bash jq gawk
COPY --from=watchdog-builder /watchdog /usr/local/bin/watchdog
COPY functions/bash/word-stats/handler.sh /app/handler.sh
RUN chmod +x /usr/local/bin/watchdog /app/handler.sh

ENV EXECUTION_MODE=STDIO
ENV WATCHDOG_CMD="/app/handler.sh"
ENV WARM=true
ENV WARM_PORT=8080
ENV TIMEOUT_MS=30000

EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/watchdog"]
