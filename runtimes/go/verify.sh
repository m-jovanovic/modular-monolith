#!/usr/bin/env bash
set -euo pipefail

FAST=false
for arg in "$@"; do
    case "$arg" in
        --fast)
            FAST=true
            ;;
        *)
            echo "Unknown argument: $arg" >&2
            exit 1
            ;;
    esac
done

GO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MIN_COVERAGE="95.0"

if [[ "${FAST}" == "true" ]]; then
    if command -v go >/dev/null 2>&1; then
        cd "${GO_ROOT}"
        echo "==> Running local go vet ./... (fast mode)"
        go vet ./...
        echo "==> Running local go test -v ./... (fast mode)"
        go test -v ./...
    else
        echo "==> Local 'go' toolchain not found; running fast verification inside golang:1.27-alpine container..."
        docker run --rm \
            -v "${GO_ROOT}:/workspace/runtimes/go" \
            -v modular-monolith-go-cache:/go/pkg/mod \
            -w /workspace/runtimes/go \
            golang:1.27-alpine \
            sh -c "go vet ./... && go test -v ./..."
    fi
    echo "==> Go 1.27 fast verification gates passed!"
    exit 0
fi

RUN_ID="$(date +%s)-$$"
PG_CONTAINER=""
RMQ_CONTAINER=""
DOCKER_NET=""
COVERAGE_FILE="${GO_ROOT}/coverage-${RUN_ID}.out"

PG_START_PID=""
RMQ_START_PID=""

cleanup() {
    # A container that is still starting in the background cannot be removed yet.
    local pid
    for pid in ${PG_START_PID} ${RMQ_START_PID}; do
        wait "${pid}" 2>/dev/null || true
    done
    rm -f "${COVERAGE_FILE}" || true
    if [[ -n "${PG_CONTAINER}" ]]; then
        docker rm -f "${PG_CONTAINER}" >/dev/null 2>&1 || true
    fi
    if [[ -n "${RMQ_CONTAINER}" ]]; then
        docker rm -f "${RMQ_CONTAINER}" >/dev/null 2>&1 || true
    fi
    if [[ -n "${DOCKER_NET}" ]]; then
        docker network rm "${DOCKER_NET}" >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT

wait_for_pg() {
    local container="$1"
    echo "==> Waiting for PostgreSQL container '${container}' to become ready..."
    for _ in $(seq 1 150); do
        if docker exec "${container}" pg_isready -h 127.0.0.1 -U modular_monolith -d modular_monolith_test >/dev/null 2>&1; then
            return 0
        fi
        sleep 0.2
    done
    echo "ERROR: PostgreSQL container '${container}' did not become ready in time." >&2
    return 1
}

wait_for_rabbitmq() {
    local container="$1"
    echo "==> Waiting for RabbitMQ container '${container}' to become ready..."
    for _ in $(seq 1 300); do
        # Not `docker exec rabbitmq-diagnostics`: run as root before the broker is up, it creates the Erlang
        # cookie the broker then cannot read, and the broker exits.
        if [[ "$(docker logs "${container}" 2>&1)" == *"Server startup complete"* ]]; then
            return 0
        fi
        sleep 0.5
    done
    echo "ERROR: RabbitMQ container '${container}' did not become ready in time." >&2
    return 1
}

# The RabbitMQ transport tests run against an ephemeral broker unless APP_TEST_RABBITMQ_URL is set.
RMQ_IMAGE="rabbitmq:4.4-alpine"

# Full verification uses the race detector, which requires cgo.
if command -v go >/dev/null 2>&1 && [[ "$(go env CGO_ENABLED)" == 1 ]]; then
    if [[ -z "${APP_TEST_RABBITMQ_URL:-}" ]]; then
        RMQ_CONTAINER="modular-monolith-go-rmq-${RUN_ID}"
        echo "==> Starting ephemeral ${RMQ_IMAGE} container '${RMQ_CONTAINER}' in background..."
        docker run -d --name "${RMQ_CONTAINER}" -p 127.0.0.1::5672 "${RMQ_IMAGE}" >/dev/null &
        RMQ_START_PID=$!
    fi
    if [[ -z "${APP_TEST_DATABASE_URL:-}" ]]; then
        PG_CONTAINER="modular-monolith-go-pg-${RUN_ID}"
        echo "==> Starting ephemeral postgres:18-alpine container '${PG_CONTAINER}' in background..."
        docker run -d --name "${PG_CONTAINER}" \
            -e POSTGRES_USER=modular_monolith \
            -e POSTGRES_PASSWORD=modular_monolith_test_password \
            -e POSTGRES_DB=modular_monolith_test \
            -p 127.0.0.1::5432 \
            postgres:18-alpine \
            postgres -c fsync=off -c synchronous_commit=off -c full_page_writes=off -c max_connections=1000 >/dev/null &
        PG_START_PID=$!
    fi

    cd "${GO_ROOT}"
    echo "==> Running local go vet ./..."
    go vet ./...

    if [[ -n "${PG_START_PID}" ]]; then
        wait "${PG_START_PID}"
        wait_for_pg "${PG_CONTAINER}"
        HOST_PORT="$(docker port "${PG_CONTAINER}" 5432/tcp | head -n1 | awk -F: '{print $NF}')"
        export APP_TEST_DATABASE_URL="postgres://modular_monolith:modular_monolith_test_password@127.0.0.1:${HOST_PORT}/modular_monolith_test?sslmode=disable"
    fi
    if [[ -n "${RMQ_START_PID}" ]]; then
        wait "${RMQ_START_PID}"
        wait_for_rabbitmq "${RMQ_CONTAINER}"
        RMQ_PORT="$(docker port "${RMQ_CONTAINER}" 5672/tcp | head -n1 | awk -F: '{print $NF}')"
        export APP_TEST_RABBITMQ_URL="amqp://guest:guest@127.0.0.1:${RMQ_PORT}/"
    fi

    echo "==> Running local go test with coverage (unit + PostgreSQL + RabbitMQ integration)..."
    # The integration tests mostly wait for PostgreSQL, so more of them run at once than there are cores.
    go test -race -count=1 -parallel 12 -coverprofile="${COVERAGE_FILE}" -coverpkg=./internal/... ./...
    REPORT=$(go tool cover -func="${COVERAGE_FILE}")
    printf "%s\n" "$REPORT"

    TOTAL="$(printf "%s\n" "$REPORT" | awk '/^total:/ { gsub(/%/, "", $NF); print $NF }')"
    echo "==> Go total statement coverage: ${TOTAL}%"
    awk -v t="${TOTAL}" -v min="${MIN_COVERAGE}" 'BEGIN { exit (t + 0 < min + 0) ? 1 : 0 }' || {
        echo "ERROR: Go statement coverage ${TOTAL}% is below the required ${MIN_COVERAGE}% threshold!" >&2
        exit 1
    }
else
    echo "==> Local Go with cgo unavailable; running full verification with coverage inside golang:1.27-bookworm..."
    # A database or broker on this machine is reached as host.docker.internal; the ephemeral ones share a network.
    DOCKER_NET_ARGS=(--add-host=host.docker.internal:host-gateway)
    CONTAINER_DB_URL="$(echo "${APP_TEST_DATABASE_URL:-}" | sed -E 's/(127\.0\.0\.1|localhost)/host.docker.internal/g')"
    CONTAINER_RMQ_URL="$(echo "${APP_TEST_RABBITMQ_URL:-}" | sed -E 's/(127\.0\.0\.1|localhost)/host.docker.internal/g')"

    if [[ -z "${CONTAINER_DB_URL}" || -z "${CONTAINER_RMQ_URL}" ]]; then
        DOCKER_NET="modular-monolith-go-net-${RUN_ID}"
        docker network create "${DOCKER_NET}" >/dev/null
        DOCKER_NET_ARGS+=(--network "${DOCKER_NET}")
    fi

    if [[ -z "${CONTAINER_RMQ_URL}" ]]; then
        RMQ_CONTAINER="modular-monolith-go-rmq-${RUN_ID}"
        echo "==> Starting ephemeral ${RMQ_IMAGE} '${RMQ_CONTAINER}'..."
        docker run -d --name "${RMQ_CONTAINER}" --network "${DOCKER_NET}" "${RMQ_IMAGE}" >/dev/null
        wait_for_rabbitmq "${RMQ_CONTAINER}"
        CONTAINER_RMQ_URL="amqp://guest:guest@${RMQ_CONTAINER}:5672/"
    fi

    if [[ -z "${CONTAINER_DB_URL}" ]]; then
        PG_CONTAINER="modular-monolith-go-pg-${RUN_ID}"
        echo "==> Starting ephemeral postgres:18-alpine '${PG_CONTAINER}'..."
        docker run -d --name "${PG_CONTAINER}" --network "${DOCKER_NET}" \
            -e POSTGRES_USER=modular_monolith \
            -e POSTGRES_PASSWORD=modular_monolith_test_password \
            -e POSTGRES_DB=modular_monolith_test \
            postgres:18-alpine \
            postgres -c fsync=off -c synchronous_commit=off -c full_page_writes=off -c max_connections=1000 >/dev/null

        wait_for_pg "${PG_CONTAINER}"

        CONTAINER_DB_URL="postgres://modular_monolith:modular_monolith_test_password@${PG_CONTAINER}:5432/modular_monolith_test?sslmode=disable"
    fi

    docker run --rm \
        "${DOCKER_NET_ARGS[@]}" \
        -e "APP_TEST_DATABASE_URL=${CONTAINER_DB_URL}" \
        -e "APP_TEST_RABBITMQ_URL=${CONTAINER_RMQ_URL}" \
        -e APP_TEST_EVENT_BUS \
        -e "MIN_COVERAGE=${MIN_COVERAGE}" \
        -v "${GO_ROOT}:/workspace/runtimes/go" \
        -v modular-monolith-go-cache:/go/pkg/mod \
        -w /workspace/runtimes/go \
        golang:1.27-bookworm \
        sh -c '
set -eu
go vet ./...
go test -race -count=1 -parallel 12 -coverprofile=/tmp/coverage.out -coverpkg=./internal/... ./...
REPORT=$(go tool cover -func=/tmp/coverage.out)
printf "%s\n" "$REPORT"
TOTAL=$(printf "%s\n" "$REPORT" | awk "/^total:/ { gsub(/%/, \"\", \$NF); print \$NF }")
echo "==> Go total statement coverage: ${TOTAL}%"
awk -v t="$TOTAL" -v min="$MIN_COVERAGE" "BEGIN { exit (t + 0 < min + 0) ? 1 : 0 }" || {
  echo "ERROR: Go statement coverage ${TOTAL}% is below the required ${MIN_COVERAGE}% threshold!" >&2
  exit 1
}
'
fi

echo "==> Go 1.27 verification gates passed!"
