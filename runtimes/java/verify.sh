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

HAS_LOCAL_MVN=false
if command -v mvn >/dev/null 2>&1; then
    HAS_LOCAL_MVN=true
fi

if [ "$FAST" = true ]; then
    echo "==> Java 27 Runtime Verification [FAST] (javac -Xlint:all -Werror + ArchUnit + Unit Tests)"
    if [ "$HAS_LOCAL_MVN" = true ]; then
        (cd "$SCRIPT_DIR" && mvn -B test)
    else
        echo "Local 'mvn' not found; executing inside Docker (maven:3.10.0-eclipse-temurin-27) with modular-monolith-m2-cache..."
        docker run --rm \
            -v "${SCRIPT_DIR}:/workspace" \
            -v "modular-monolith-m2-cache:/root/.m2" \
            -w /workspace \
            maven:3.10.0-eclipse-temurin-27 \
            mvn -B test
    fi
    echo "==> Java 27 fast verification passed with zero warnings!"
    exit 0
fi

echo "==> Java 27 Runtime Verification [FULL] (javac -Werror + ArchUnit + Unit + PostgreSQL Integration + JaCoCo >= 90%)"

EXTERNAL_DB=false
if [ -n "${APP_TEST_DATABASE_URL:-}" ] || [ -n "${SPRING_DATASOURCE_URL:-}" ]; then
    EXTERNAL_DB=true
fi

SUFFIX="$$-$(date +%s)"
PG_CONTAINER="modular-monolith-java-test-pg-${SUFFIX}"
NET_NAME="modular-monolith-java-test-net-${SUFFIX}"
STARTED_PG=false
CREATED_NET=false

cleanup() {
    if [ "$STARTED_PG" = true ]; then
        docker rm -f "$PG_CONTAINER" >/dev/null 2>&1 || true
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

if [ "$HAS_LOCAL_MVN" = true ]; then
    PG_START_PID=""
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

    (cd "$SCRIPT_DIR" && mvn -B test-compile)

    if [ -n "$PG_START_PID" ]; then
        wait "$PG_START_PID"
        wait_postgres_ready "$PG_CONTAINER"

        HOST_PORT="$(docker port "$PG_CONTAINER" 5432/tcp | head -n 1 | awk -F: '{print $NF}')"
        export APP_TEST_DATABASE_URL="postgres://modular_monolith:modular_monolith_dev_password@127.0.0.1:${HOST_PORT}/modular_monolith"
        export DATABASE_URL="$APP_TEST_DATABASE_URL"
        export SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:${HOST_PORT}/modular_monolith"
        export SPRING_DATASOURCE_USERNAME="modular_monolith"
        export SPRING_DATASOURCE_PASSWORD="modular_monolith_dev_password"
    fi
    (cd "$SCRIPT_DIR" && mvn -B verify)
else
    echo "Local 'mvn' not found; executing inside Docker (maven:3.10.0-eclipse-temurin-27) with modular-monolith-m2-cache..."
    if [ "$EXTERNAL_DB" = false ]; then
        docker network create "$NET_NAME" >/dev/null
        CREATED_NET=true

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

        docker run --rm \
            --network "$NET_NAME" \
            -v "${SCRIPT_DIR}:/workspace" \
            -v "modular-monolith-m2-cache:/root/.m2" \
            -w /workspace \
            -e "APP_TEST_DATABASE_URL=postgres://modular_monolith:modular_monolith_dev_password@postgres:5432/modular_monolith" \
            -e "DATABASE_URL=postgres://modular_monolith:modular_monolith_dev_password@postgres:5432/modular_monolith" \
            -e "SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/modular_monolith" \
            -e "SPRING_DATASOURCE_USERNAME=modular_monolith" \
            -e "SPRING_DATASOURCE_PASSWORD=modular_monolith_dev_password" \
            maven:3.10.0-eclipse-temurin-27 \
            mvn -B verify
    else
        ENV_ARGS=()
        for var in APP_TEST_DATABASE_URL DATABASE_URL SPRING_DATASOURCE_URL SPRING_DATASOURCE_USERNAME SPRING_DATASOURCE_PASSWORD; do
            if [ -n "${!var:-}" ]; then
                ENV_ARGS+=(-e "${var}=${!var}")
            fi
        done
        docker run --rm \
            --add-host=host.docker.internal:host-gateway \
            "${ENV_ARGS[@]}" \
            -v "${SCRIPT_DIR}:/workspace" \
            -v "modular-monolith-m2-cache:/root/.m2" \
            -w /workspace \
            maven:3.10.0-eclipse-temurin-27 \
            mvn -B verify
    fi
fi

echo "==> Java 27 full verification passed with zero warnings and >= 90% JaCoCo line coverage!"
