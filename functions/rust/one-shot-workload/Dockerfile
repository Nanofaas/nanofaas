# Builds a static musl binary on the target platform, as runtimes/watchdog does.
FROM docker.io/library/rust:1.100-alpine AS build
RUN apk add --no-cache musl-dev ca-certificates
COPY sdks/rust /src/sdks/rust
COPY functions/rust/one-shot-workload /src/functions/rust/one-shot-workload
WORKDIR /src/functions/rust/one-shot-workload
RUN RUST_TARGET="$(uname -m)-unknown-linux-musl" && \
    RUSTFLAGS='-C target-feature=+crt-static' cargo build --locked --release --target "$RUST_TARGET" && \
    cp "target/${RUST_TARGET}/release/one-shot-workload" /out

FROM scratch
# scratch has no CA bundle: HTTPS calls from the handler need one to verify certificates.
COPY --from=build /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/
COPY --from=build /out /app/one-shot-workload
EXPOSE 8080
USER 65534:65534
ENTRYPOINT ["/app/one-shot-workload"]
