# syntax=docker/dockerfile:1
FROM rust:1-bookworm AS build
WORKDIR /src/runtimes/rust

COPY runtimes/rust/Cargo.toml ./Cargo.toml
COPY runtimes/rust/Cargo.lock* ./
COPY runtimes/rust/crates ./crates

RUN --mount=type=cache,target=/usr/local/cargo/registry \
    --mount=type=cache,target=/usr/local/cargo/git \
    --mount=type=cache,target=/src/runtimes/rust/target \
    cargo build --release -p orbit-api && \
    cp /src/runtimes/rust/target/release/orbit-api /usr/local/bin/orbit-api

FROM debian:bookworm-slim AS final
RUN apt-get update && \
    apt-get install -y --no-install-recommends ca-certificates && \
    rm -rf /var/lib/apt/lists/* && \
    useradd --system --uid 10001 --create-home orbit

WORKDIR /app
COPY --from=build /usr/local/bin/orbit-api /app/orbit-api

USER orbit
ENV PORT=8080
EXPOSE 8080

ENTRYPOINT ["/app/orbit-api"]
