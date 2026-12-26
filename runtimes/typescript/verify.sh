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

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "${SCRIPT_DIR}"

CONTAINER_NAME=""
RMQ_CONTAINER_NAME=""
PG_START_PID=""
RMQ_START_PID=""
cleanup() {
  # A container that is still starting cannot be removed yet.
  for pid in ${PG_START_PID} ${RMQ_START_PID}; do
    wait "${pid}" 2>/dev/null || true
  done
  if [ -n "${CONTAINER_NAME}" ]; then
    echo "==> [TypeScript] Cleaning up ephemeral PostgreSQL container..."
    docker rm -f "${CONTAINER_NAME}" >/dev/null 2>&1 || true
  fi
  if [ -n "${RMQ_CONTAINER_NAME}" ]; then
    echo "==> [TypeScript] Cleaning up ephemeral RabbitMQ container..."
    docker rm -f "${RMQ_CONTAINER_NAME}" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

if [ "${FAST}" != true ] && [ -z "${APP_TEST_DATABASE_URL:-}" ]; then
  CONTAINER_NAME="modular-monolith-ts-pg-$(date +%s)-$$"
  echo "==> [TypeScript] Starting ephemeral postgres:18-alpine container (${CONTAINER_NAME}) in background..."
  docker run -d \
    --name "${CONTAINER_NAME}" \
    -p 127.0.0.1::5432 \
    -e POSTGRES_DB=modular_monolith_test \
    -e POSTGRES_USER=modular_monolith \
    -e POSTGRES_PASSWORD=modular_monolith \
    postgres:18-alpine \
    postgres -c fsync=off -c synchronous_commit=off -c full_page_writes=off >/dev/null &
  PG_START_PID=$!
fi

# The RabbitMQ transport tests run against an ephemeral broker unless APP_TEST_RABBITMQ_URL is set.
if [ "${FAST}" != true ] && [ -z "${APP_TEST_RABBITMQ_URL:-}" ]; then
  RMQ_CONTAINER_NAME="modular-monolith-ts-rmq-$(date +%s)-$$"
  echo "==> [TypeScript] Starting ephemeral rabbitmq:4.4-alpine container (${RMQ_CONTAINER_NAME}) in background..."
  docker run -d --name "${RMQ_CONTAINER_NAME}" -p 127.0.0.1::5672 rabbitmq:4.4-alpine >/dev/null &
  RMQ_START_PID=$!
fi

if [ ! -d "node_modules" ]; then
  echo "==> [TypeScript] Installing npm dependencies (npm ci)..."
  npm ci
fi

echo "==> [TypeScript] Running strict TypeScript compiler gate & production dist build in parallel..."
npm run lint &
PID_LINT=$!
npm run build &
PID_BUILD=$!
wait "${PID_LINT}"
wait "${PID_BUILD}"

if [ "${FAST}" = true ]; then
  echo "==> [TypeScript] Running fast verification (Architecture, Schema-per-Module, and Unit tests)..."
  unset APP_TEST_DATABASE_URL APP_TEST_RABBITMQ_URL APP_TEST_EVENT_BUS
  npm test
else
  if [ -n "${PG_START_PID}" ]; then
    wait "${PG_START_PID}"
    PORT_MAPPING="$(docker port "${CONTAINER_NAME}" 5432/tcp | head -n 1)"
    HOST_PORT="${PORT_MAPPING##*:}"

    READY=false
    for _ in $(seq 1 150); do
      if docker exec "${CONTAINER_NAME}" pg_isready -h 127.0.0.1 -U modular_monolith -d modular_monolith_test >/dev/null 2>&1; then
        READY=true
        break
      fi
      sleep 0.2
    done

    if [ "${READY}" != true ]; then
      echo "Timed out waiting for PostgreSQL container (${CONTAINER_NAME}) to become ready." >&2
      exit 1
    fi

    export APP_TEST_DATABASE_URL="postgres://modular_monolith:modular_monolith@127.0.0.1:${HOST_PORT}/modular_monolith_test"
    echo "==> [TypeScript] PostgreSQL 18 ready on 127.0.0.1:${HOST_PORT}"
  fi

  if [ -n "${RMQ_START_PID}" ]; then
    wait "${RMQ_START_PID}"
    READY=false
    for _ in $(seq 1 300); do
      # Not `docker exec rabbitmq-diagnostics`: run as root before the broker is up, it creates the Erlang
      # cookie the broker then cannot read, and the broker exits.
      if [[ "$(docker logs "${RMQ_CONTAINER_NAME}" 2>&1)" == *"Server startup complete"* ]]; then
        READY=true
        break
      fi
      sleep 0.5
    done

    if [ "${READY}" != true ]; then
      echo "Timed out waiting for RabbitMQ container (${RMQ_CONTAINER_NAME}) to become ready." >&2
      exit 1
    fi

    PORT_MAPPING="$(docker port "${RMQ_CONTAINER_NAME}" 5672/tcp | head -n 1)"
    export APP_TEST_RABBITMQ_URL="amqp://guest:guest@127.0.0.1:${PORT_MAPPING##*:}/"
    echo "==> [TypeScript] RabbitMQ ready on 127.0.0.1:${PORT_MAPPING##*:}"
  fi

  echo "==> [TypeScript] Running Architecture, Unit, PostgreSQL & RabbitMQ Integration tests with the line coverage gate (test:coverage in package.json)..."
  npm run test:coverage
fi

echo "==> [TypeScript] ALL VERIFICATION GATES PASSED."
