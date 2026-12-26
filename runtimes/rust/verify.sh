#!/usr/bin/env bash
set -euo pipefail

FAST=false
for arg in "$@"; do
    case "$arg" in
        --fast|-Fast) FAST=true ;;
        *)
            echo "Unknown argument: $arg" >&2
            exit 2
            ;;
    esac
done

RUST_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# Keep Cargo's mtime-based build artifacts local to this checkout.
TARGET_VOLUME="modular-monolith-rust-target-$(printf '%s' "$RUST_ROOT" | cksum | cut -d' ' -f1)"

COV_IGNORE_REGEX='(architecture-tests|/tests/|/main\.rs$)'
MIN_LINE_COVERAGE=95
RMQ_IMAGE="rabbitmq:4.4-alpine"

PG_CONTAINER=""
RMQ_CONTAINER=""
TEST_NETWORK=""

PG_START_PID=""
RMQ_START_PID=""

cleanup() {
    # A container that is still being created cannot be removed yet.
    if [[ -n "$PG_START_PID" ]]; then
        wait "$PG_START_PID" 2>/dev/null || true
    fi
    if [[ -n "$RMQ_START_PID" ]]; then
        wait "$RMQ_START_PID" 2>/dev/null || true
    fi
    if [[ -n "$PG_CONTAINER" ]]; then
        docker rm -f "$PG_CONTAINER" >/dev/null 2>&1 || true
    fi
    if [[ -n "$RMQ_CONTAINER" ]]; then
        docker rm -f "$RMQ_CONTAINER" >/dev/null 2>&1 || true
    fi
    if [[ -n "$TEST_NETWORK" ]]; then
        docker network rm "$TEST_NETWORK" >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT

wait_for_postgres() {
    local container_name="$1"
    for _ in $(seq 1 150); do
        if docker exec "$container_name" pg_isready -h 127.0.0.1 -U modular_monolith -d modular_monolith_test >/dev/null 2>&1; then
            return 0
        fi
        sleep 0.2
    done
    echo "Timed out waiting for ephemeral PostgreSQL container '$container_name' to become ready." >&2
    return 1
}

wait_for_rabbitmq() {
    local container_name="$1"
    for _ in $(seq 1 300); do
        # Not `docker exec rabbitmq-diagnostics`: run as root before the broker is up, it creates the Erlang
        # cookie the broker then cannot read, and the broker exits.
        if [[ "$(docker logs "$container_name" 2>&1)" == *"Server startup complete"* ]]; then
            return 0
        fi
        sleep 0.5
    done
    echo "Timed out waiting for ephemeral RabbitMQ container '$container_name' to become ready." >&2
    return 1
}

# The RabbitMQ transport test runs against an ephemeral broker unless APP_TEST_RABBITMQ_URL is set.
if command -v cargo >/dev/null 2>&1; then
    cd "$RUST_ROOT"

    TOOLS_PID=""
    CARGO_BIN_DIR="${CARGO_HOME:-$HOME/.cargo}/bin"
    export PATH="${CARGO_BIN_DIR}:$PATH"

    if [[ "$FAST" != "true" ]]; then
        if [[ -z "${APP_TEST_DATABASE_URL:-}" ]]; then
            SUFFIX="$(date +%s)-$$"
            PG_CONTAINER="modular-monolith-rust-test-pg-${SUFFIX}"
            echo "==> [Rust] Starting ephemeral postgres:18-alpine container (${PG_CONTAINER}) in background..."
            docker run -d --rm \
                --name "$PG_CONTAINER" \
                -p 127.0.0.1::5432 \
                -e POSTGRES_USER=modular_monolith \
                -e POSTGRES_PASSWORD=modular_monolith_test_pw \
                -e POSTGRES_DB=modular_monolith_test \
                postgres:18-alpine \
                postgres -c fsync=off -c synchronous_commit=off -c full_page_writes=off -c max_connections=1000 >/dev/null &
            PG_START_PID=$!
        fi
        if [[ -z "${APP_TEST_RABBITMQ_URL:-}" ]]; then
            RMQ_CONTAINER="modular-monolith-rust-test-rmq-$(date +%s)-$$"
            echo "==> [Rust] Starting ephemeral ${RMQ_IMAGE} container (${RMQ_CONTAINER}) in background..."
            docker run -d --rm --name "$RMQ_CONTAINER" -p 127.0.0.1::5672 "$RMQ_IMAGE" >/dev/null &
            RMQ_START_PID=$!
        fi

        (
            if ! command -v cargo-llvm-cov >/dev/null 2>&1; then
                mkdir -p "$CARGO_BIN_DIR"
                if [[ "$(uname -s)" == "Linux" ]]; then
                    ARCH="$(uname -m)"
                    echo "==> [Rust] Downloading prebuilt cargo-llvm-cov for ${ARCH}-unknown-linux-gnu..."
                    if ! curl -LsSf "https://github.com/taiki-e/cargo-llvm-cov/releases/latest/download/cargo-llvm-cov-${ARCH}-unknown-linux-gnu.tar.gz" | tar xzf - -C "$CARGO_BIN_DIR"; then
                        echo "==> [Rust] Prebuilt download failed; falling back to cargo install cargo-llvm-cov --locked..."
                        cargo install cargo-llvm-cov --locked
                    fi
                else
                    cargo install cargo-llvm-cov --locked
                fi
            fi
        ) &
        TOOLS_PID=$!
    fi

    LLVM_TOOLS_PID=""
    if [[ "$FAST" != "true" ]] && ! rustup component list --installed | grep -q llvm-tools; then
        echo "==> [Rust] Installing rustup component llvm-tools-preview in background..."
        rustup component add llvm-tools-preview &
        LLVM_TOOLS_PID=$!
    fi

    echo "==> [Rust] Running cargo clippy --workspace --all-targets -- -D warnings..."
    cargo clippy --workspace --all-targets -- -D warnings

    if [[ "$FAST" == "true" ]]; then
        echo "==> [Rust] Running fast test suite (cargo test --workspace)..."
        cargo test --workspace
    else
        if [[ -n "$LLVM_TOOLS_PID" ]]; then
            wait "$LLVM_TOOLS_PID"
        fi
        if [[ -n "$PG_START_PID" ]]; then
            wait "$PG_START_PID"
            wait_for_postgres "$PG_CONTAINER"
            HOST_PORT="$(docker port "$PG_CONTAINER" 5432/tcp | head -n 1 | awk -F: '{print $NF}')"
            export APP_TEST_DATABASE_URL="postgres://modular_monolith:modular_monolith_test_pw@127.0.0.1:${HOST_PORT}/modular_monolith_test"
        fi
        if [[ -n "$RMQ_START_PID" ]]; then
            wait "$RMQ_START_PID"
            wait_for_rabbitmq "$RMQ_CONTAINER"
            RMQ_PORT="$(docker port "$RMQ_CONTAINER" 5672/tcp | head -n 1 | awk -F: '{print $NF}')"
            export APP_TEST_RABBITMQ_URL="amqp://guest:guest@127.0.0.1:${RMQ_PORT}/"
        fi
        if [[ -n "$TOOLS_PID" ]]; then
            wait "$TOOLS_PID"
        fi

        echo "==> [Rust] Running cargo llvm-cov --workspace (threshold >= ${MIN_LINE_COVERAGE}% lines)..."
        # The integration tests mostly wait for PostgreSQL, so more of them run at once than there are cores.
        RUST_TEST_THREADS=16 cargo llvm-cov --workspace --ignore-filename-regex "$COV_IGNORE_REGEX" --fail-under-lines "$MIN_LINE_COVERAGE" --show-missing-lines -- --include-ignored
    fi
else
    echo "==> [Rust] Local cargo not found; running verification inside rust:1-trixie Docker container..."
    if [[ "$FAST" == "true" ]]; then
        docker run --rm \
            -v "${RUST_ROOT}:/workspace" \
            -v "modular-monolith-rustup:/usr/local/rustup" \
            -v "modular-monolith-cargo-registry:/usr/local/cargo/registry" \
            -v "modular-monolith-cargo-git:/usr/local/cargo/git" \
            -v "${TARGET_VOLUME}:/workspace/target" \
            -w /workspace \
            rust:1-trixie \
            sh -c "(cargo clippy --version >/dev/null 2>&1 || rustup component add clippy) && cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace"
    else
        DOCKER_EXTRA_ARGS=(--add-host=host.docker.internal:host-gateway)
        SUFFIX="$(date +%s)-$$"
        if [[ -z "${APP_TEST_DATABASE_URL:-}" || -z "${APP_TEST_RABBITMQ_URL:-}" ]]; then
            TEST_NETWORK="modular-monolith-rust-test-net-${SUFFIX}"
            docker network create "$TEST_NETWORK" >/dev/null
            DOCKER_EXTRA_ARGS+=(--network "$TEST_NETWORK")
        fi
        if [[ -z "${APP_TEST_RABBITMQ_URL:-}" ]]; then
            RMQ_CONTAINER="modular-monolith-rust-test-rmq-${SUFFIX}"
            echo "==> [Rust] Starting ephemeral ${RMQ_IMAGE} container (${RMQ_CONTAINER})..."
            docker run -d --rm --name "$RMQ_CONTAINER" --network "$TEST_NETWORK" --network-alias rabbitmq "$RMQ_IMAGE" >/dev/null
            DOCKER_EXTRA_ARGS+=(-e "APP_TEST_RABBITMQ_URL=amqp://guest:guest@rabbitmq:5672/")
        else
            DOCKER_EXTRA_ARGS+=(-e "APP_TEST_RABBITMQ_URL=${APP_TEST_RABBITMQ_URL}")
        fi
        if [[ -z "${APP_TEST_DATABASE_URL:-}" ]]; then
            PG_CONTAINER="modular-monolith-rust-test-pg-${SUFFIX}"
            echo "==> [Rust] Starting ephemeral postgres:18-alpine container (${PG_CONTAINER})..."
            docker run -d --rm \
                --name "$PG_CONTAINER" \
                --network "$TEST_NETWORK" \
                --network-alias postgres \
                -e POSTGRES_USER=modular_monolith \
                -e POSTGRES_PASSWORD=modular_monolith_test_pw \
                -e POSTGRES_DB=modular_monolith_test \
                postgres:18-alpine \
                postgres -c fsync=off -c synchronous_commit=off -c full_page_writes=off -c max_connections=1000 >/dev/null
            wait_for_postgres "$PG_CONTAINER"
            DOCKER_EXTRA_ARGS+=(-e "APP_TEST_DATABASE_URL=postgres://modular_monolith:modular_monolith_test_pw@postgres:5432/modular_monolith_test")
        else
            DOCKER_EXTRA_ARGS+=(-e "APP_TEST_DATABASE_URL=${APP_TEST_DATABASE_URL}")
        fi
        if [[ -n "$RMQ_CONTAINER" ]]; then
            wait_for_rabbitmq "$RMQ_CONTAINER"
        fi

        CONTAINER_CMD='
set -eu
export PATH="/opt/modular-monolith-cargo-tools/bin:$PATH"
mkdir -p /opt/modular-monolith-cargo-tools/bin
(cargo clippy --version >/dev/null 2>&1 || rustup component add clippy)
(rustup component list --installed | grep -q llvm-tools || rustup component add llvm-tools-preview)
if ! command -v cargo-llvm-cov >/dev/null 2>&1; then
    ARCH="$(uname -m)"
    echo "==> [Rust] Downloading prebuilt cargo-llvm-cov for ${ARCH}-unknown-linux-gnu..."
    if ! curl -LsSf "https://github.com/taiki-e/cargo-llvm-cov/releases/latest/download/cargo-llvm-cov-${ARCH}-unknown-linux-gnu.tar.gz" | tar xzf - -C /opt/modular-monolith-cargo-tools/bin; then
        echo "==> [Rust] Prebuilt download failed; falling back to cargo install cargo-llvm-cov --locked..."
        cargo install cargo-llvm-cov --locked --root /opt/modular-monolith-cargo-tools
    fi
fi
echo "==> [Rust] Running cargo clippy --workspace --all-targets -- -D warnings..."
cargo clippy --workspace --all-targets -- -D warnings
echo "==> [Rust] Running cargo llvm-cov --workspace (threshold >= ${MIN_LINE_COVERAGE}% lines)..."
RUST_TEST_THREADS=16 cargo llvm-cov --workspace --ignore-filename-regex '\''(architecture-tests|/tests/|/main\.rs$)'\'' --fail-under-lines "$MIN_LINE_COVERAGE" --show-missing-lines -- --include-ignored
'
        docker run --rm \
            "${DOCKER_EXTRA_ARGS[@]}" \
            -e "MIN_LINE_COVERAGE=${MIN_LINE_COVERAGE}" \
            -e APP_TEST_EVENT_BUS \
            -v "${RUST_ROOT}:/workspace" \
            -v "modular-monolith-rustup:/usr/local/rustup" \
            -v "modular-monolith-cargo-registry:/usr/local/cargo/registry" \
            -v "modular-monolith-cargo-git:/usr/local/cargo/git" \
            -v "modular-monolith-cargo-tools:/opt/modular-monolith-cargo-tools" \
            -v "${TARGET_VOLUME}:/workspace/target" \
            -w /workspace \
            rust:1-trixie \
            sh -c "$CONTAINER_CMD"
    fi
fi

if [[ "$FAST" == "true" ]]; then
    echo "==> [Rust] Fast gate passed: clippy (-D warnings), unit tests, and architecture guardrails."
else
    echo "==> [Rust] Full gate passed: clippy (-D warnings), unit + PostgreSQL + RabbitMQ integration tests, architecture guardrails, and >= ${MIN_LINE_COVERAGE}% line coverage."
fi
