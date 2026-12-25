# syntax=docker/dockerfile:1
FROM lukemathwalker/cargo-chef:latest-rust-1-trixie AS chef
WORKDIR /src/runtimes/rust

FROM chef AS planner
COPY runtimes/rust/Cargo.toml ./Cargo.toml
COPY runtimes/rust/Cargo.lock* ./
COPY runtimes/rust/crates ./crates
RUN cargo chef prepare --recipe-path recipe.json

FROM chef AS build
ARG CARGO_PROFILE=release
COPY --from=planner /src/runtimes/rust/recipe.json recipe.json
RUN cargo chef cook --profile "${CARGO_PROFILE}" --recipe-path recipe.json -p modular-monolith-api

COPY runtimes/rust/Cargo.toml ./Cargo.toml
COPY runtimes/rust/Cargo.lock* ./
COPY runtimes/rust/crates ./crates
# A checkout can have older timestamps than cached artifacts; recheck workspace crates.
RUN find crates -type f -exec touch {} + && \
    cargo build --profile "${CARGO_PROFILE}" -p modular-monolith-api && \
    cp "/src/runtimes/rust/target/${CARGO_PROFILE}/modular-monolith-api" /usr/local/bin/modular-monolith-api

FROM debian:trixie-slim AS final
RUN apt-get update && \
    apt-get install -y --no-install-recommends ca-certificates && \
    rm -rf /var/lib/apt/lists/* && \
    useradd --system --uid 10001 --create-home modular_monolith

WORKDIR /app
COPY --from=build /usr/local/bin/modular-monolith-api /app/modular-monolith-api

USER modular_monolith
EXPOSE 8080

ENTRYPOINT ["/app/modular-monolith-api"]
