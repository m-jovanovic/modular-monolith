#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FAST=false

for arg in "$@"; do
    case "$arg" in
        --fast|-Fast)
            FAST=true
            ;;
    esac
done

# Git Bash on Windows rewrites arguments like /workspace into Windows paths. Turn that off and hand Docker
# the host paths in their Windows form. Elsewhere `pwd -W` does not exist.
export MSYS_NO_PATHCONV=1

# Gradle's cache locks do not work between containers, so every checkout has a cache volume of its own.
GRADLE_CACHE="modular-monolith-gradle-cache-$(printf '%s' "$SCRIPT_DIR" | cksum | cut -d ' ' -f 1)"
host_path() { (cd "$1" && { pwd -W 2>/dev/null || pwd; }); }
HOST_DIR="$(host_path "$SCRIPT_DIR")"

# The architecture tests compare the modules with the manifest at the repository root, above the mounted runtime.
MANIFEST_MOUNT=()
if [ -f "$SCRIPT_DIR/../../modular-monolith.json" ]; then
    MANIFEST_MOUNT=(-v "$(host_path "$SCRIPT_DIR/../..")/modular-monolith.json:/modular-monolith.json:ro")
fi

HAS_LOCAL_GRADLE=false
if command -v gradle >/dev/null 2>&1; then
    HAS_LOCAL_GRADLE=true
fi

if [ "$FAST" = true ]; then
    echo "==> Kotlin 2.5 Runtime Verification [FAST] (kotlinc allWarningsAsErrors + Architecture + Unit Tests)"
    if [ "$HAS_LOCAL_GRADLE" = true ]; then
        (cd "$SCRIPT_DIR" && gradle --no-daemon test --rerun)
    else
        echo "Local 'gradle' not found; executing inside Docker (gradle:9.8.1-jdk27) with ${GRADLE_CACHE}..."
        docker run --rm \
            ${MANIFEST_MOUNT[@]+"${MANIFEST_MOUNT[@]}"} \
            -v "${HOST_DIR}:/workspace" \
            -v "${GRADLE_CACHE}:/home/gradle/.gradle" \
            -w /workspace \
            gradle:9.8.1-jdk27 \
            gradle --no-daemon test --rerun
    fi
    echo "==> Kotlin 2.5 fast verification passed with zero warnings!"
    exit 0
fi

echo "==> Kotlin 2.5 Runtime Verification [FULL] (kotlinc allWarningsAsErrors + Architecture + Unit + PostgreSQL + RabbitMQ Integration + Kover line coverage gate)"

EXTERNAL_DB=false
if [ -n "${APP_TEST_DATABASE_URL:-}" ]; then
    EXTERNAL_DB=true
fi

SUFFIX="$$-$(date +%s)"
PG_CONTAINER="modular-monolith-kotlin-test-pg-${SUFFIX}"
NET_NAME="modular-monolith-kotlin-test-net-${SUFFIX}"
RMQ_CONTAINER="modular-monolith-kotlin-test-rmq-${SUFFIX}"
RMQ_IMAGE="rabbitmq:4.2-alpine"
STARTED_PG=false
STARTED_RMQ=false
CREATED_NET=false

cleanup() {
    if [ "$STARTED_PG" = true ]; then
        docker rm -f "$PG_CONTAINER" >/dev/null 2>&1 || true
    fi
    if [ "$STARTED_RMQ" = true ]; then
        docker rm -f "$RMQ_CONTAINER" >/dev/null 2>&1 || true
    fi
    if [ "$CREATED_NET" = true ]; then
        docker network rm "$NET_NAME" >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT

wait_postgres_ready() {
    local container="$1"
    for _ in $(seq 1 150); do
        if docker exec "$container" pg_isready -U modular_monolith -d modular_monolith >/dev/null 2>&1; then
            return 0
        fi
        sleep 0.2
    done
    echo "PostgreSQL container '$container' did not become ready in time." >&2
    return 1
}

wait_rabbitmq_ready() {
    local container="$1"
    for _ in $(seq 1 300); do
        # Not `docker exec rabbitmq-diagnostics`: run as root before the broker is up, it creates the Erlang
        # cookie the broker then cannot read, and the broker exits.
        if [[ "$(docker logs "$container" 2>&1)" == *"Server startup complete"* ]]; then
            return 0
        fi
        sleep 0.5
    done
    echo "RabbitMQ container '$container' did not become ready in time." >&2
    return 1
}

# The RabbitMQ transport test runs against an ephemeral broker unless APP_TEST_RABBITMQ_URL is set.
if [ "$HAS_LOCAL_GRADLE" = true ]; then
    PG_START_PID=""
    RMQ_START_PID=""
    if [ -z "${APP_TEST_RABBITMQ_URL:-}" ]; then
        echo "Starting ephemeral ${RMQ_IMAGE} container ($RMQ_CONTAINER) in background..."
        docker run -d --rm --name "$RMQ_CONTAINER" -p 127.0.0.1:0:5672 "$RMQ_IMAGE" >/dev/null &
        RMQ_START_PID=$!
        STARTED_RMQ=true
    fi
    if [ "$EXTERNAL_DB" = false ]; then
        echo "Starting ephemeral postgres:18-alpine container ($PG_CONTAINER) in background..."
        docker run -d --rm \
            --name "$PG_CONTAINER" \
            -e POSTGRES_USER=modular_monolith \
            -e POSTGRES_PASSWORD=modular_monolith_dev_password \
            -e POSTGRES_DB=modular_monolith \
            -p 127.0.0.1:0:5432 \
            postgres:18-alpine \
            postgres -c fsync=off -c synchronous_commit=off -c full_page_writes=off >/dev/null &
        PG_START_PID=$!
        STARTED_PG=true
    fi

    # On an ephemeral CI runner, reuse the warm JVM once the services are ready.
    GRADLE_MODE=--no-daemon
    if [ "${GITHUB_ACTIONS:-}" = "true" ]; then
        GRADLE_MODE=--daemon
    fi
    (cd "$SCRIPT_DIR" && gradle "$GRADLE_MODE" testClasses)

    if [ -n "$PG_START_PID" ]; then
        wait "$PG_START_PID"
        wait_postgres_ready "$PG_CONTAINER"

        HOST_PORT="$(docker port "$PG_CONTAINER" 5432/tcp | head -n 1 | awk -F: '{print $NF}')"
        export APP_TEST_DATABASE_URL="postgres://modular_monolith:modular_monolith_dev_password@127.0.0.1:${HOST_PORT}/modular_monolith"
        export DATABASE_URL="$APP_TEST_DATABASE_URL"
    fi
    if [ -n "$RMQ_START_PID" ]; then
        wait "$RMQ_START_PID"
        wait_rabbitmq_ready "$RMQ_CONTAINER"
        RMQ_PORT="$(docker port "$RMQ_CONTAINER" 5672/tcp | head -n 1 | awk -F: '{print $NF}')"
        export APP_TEST_RABBITMQ_URL="amqp://guest:guest@127.0.0.1:${RMQ_PORT}/"
    fi
    (cd "$SCRIPT_DIR" && gradle "$GRADLE_MODE" test --rerun check koverVerify)
else
    echo "Local 'gradle' not found; executing inside Docker (gradle:9.8.1-jdk27) with ${GRADLE_CACHE}..."
    RMQ_URL="${APP_TEST_RABBITMQ_URL:-}"
    if [ "$EXTERNAL_DB" = false ]; then
        docker network create "$NET_NAME" >/dev/null
        CREATED_NET=true

        if [ -z "$RMQ_URL" ]; then
            echo "Starting ephemeral ${RMQ_IMAGE} container ($RMQ_CONTAINER) on network '$NET_NAME'..."
            docker run -d --rm --name "$RMQ_CONTAINER" --network "$NET_NAME" --network-alias rabbitmq "$RMQ_IMAGE" >/dev/null
            STARTED_RMQ=true
            RMQ_URL="amqp://guest:guest@rabbitmq:5672/"
        fi

        echo "Starting ephemeral postgres:18-alpine container ($PG_CONTAINER) on network '$NET_NAME'..."
        docker run -d --rm \
            --name "$PG_CONTAINER" \
            --network "$NET_NAME" \
            --network-alias postgres \
            -e POSTGRES_USER=modular_monolith \
            -e POSTGRES_PASSWORD=modular_monolith_dev_password \
            -e POSTGRES_DB=modular_monolith \
            postgres:18-alpine >/dev/null
        STARTED_PG=true
        wait_postgres_ready "$PG_CONTAINER"
        if [ "$STARTED_RMQ" = true ]; then
            wait_rabbitmq_ready "$RMQ_CONTAINER"
        fi

        docker run --rm \
            --network "$NET_NAME" \
            ${MANIFEST_MOUNT[@]+"${MANIFEST_MOUNT[@]}"} \
            -v "${HOST_DIR}:/workspace" \
            -v "${GRADLE_CACHE}:/home/gradle/.gradle" \
            -w /workspace \
            -e "APP_TEST_DATABASE_URL=postgres://modular_monolith:modular_monolith_dev_password@postgres:5432/modular_monolith" \
            -e "DATABASE_URL=postgres://modular_monolith:modular_monolith_dev_password@postgres:5432/modular_monolith" \
            -e "APP_TEST_RABBITMQ_URL=${RMQ_URL}" \
            gradle:9.8.1-jdk27 \
            gradle --no-daemon test --rerun check koverVerify
    else
        ENV_ARGS=()
        for var in APP_TEST_DATABASE_URL APP_TEST_RABBITMQ_URL DATABASE_URL; do
            if [ -n "${!var:-}" ]; then
                ENV_ARGS+=(-e "${var}=${!var}")
            fi
        done
        docker run --rm \
            --add-host=host.docker.internal:host-gateway \
            "${ENV_ARGS[@]}" \
            ${MANIFEST_MOUNT[@]+"${MANIFEST_MOUNT[@]}"} \
            -v "${HOST_DIR}:/workspace" \
            -v "${GRADLE_CACHE}:/home/gradle/.gradle" \
            -w /workspace \
            gradle:9.8.1-jdk27 \
            gradle --no-daemon test --rerun check koverVerify
    fi
fi

echo "==> Kotlin 2.5 full verification passed with zero warnings and the Kover line coverage gate (build.gradle.kts)!"
