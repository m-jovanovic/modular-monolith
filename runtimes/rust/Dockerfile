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
RUN cargo chef cook --profile "${CARGO_PROFILE}" --recipe-path recipe.json -p orbit-api

COPY runtimes/rust/Cargo.toml ./Cargo.toml
COPY runtimes/rust/Cargo.lock* ./
COPY runtimes/rust/crates ./crates
# A checkout can have older timestamps than cached artifacts; recheck workspace crates.
RUN find crates -type f -exec touch {} + && \
    cargo build --profile "${CARGO_PROFILE}" -p orbit-api && \
    PROFILE_DIR="${CARGO_PROFILE}" && \
    if [ "${PROFILE_DIR}" = "dev" ]; then PROFILE_DIR="debug"; fi && \
    cp "/src/runtimes/rust/target/${PROFILE_DIR}/orbit-api" /usr/local/bin/orbit-api

FROM debian:trixie-slim AS final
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
