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
PG_START_PID=""
cleanup() {
  if [ -n "${CONTAINER_NAME}" ]; then
    echo "==> [Orbit TypeScript] Cleaning up ephemeral PostgreSQL container..."
    docker rm -f "${CONTAINER_NAME}" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

if [ "${FAST}" != true ] && [ -z "${ORBIT_TEST_DATABASE_URL:-}" ]; then
  CONTAINER_NAME="orbit-ts-pg-$(date +%s)-$$"
  echo "==> [Orbit TypeScript] Starting ephemeral postgres:18-alpine container (${CONTAINER_NAME}) in background..."
  docker run -d \
    --name "${CONTAINER_NAME}" \
    -p 127.0.0.1::5432 \
    -e POSTGRES_DB=orbit_test \
    -e POSTGRES_USER=orbit \
    -e POSTGRES_PASSWORD=orbit \
    postgres:18-alpine \
    postgres -c fsync=off -c synchronous_commit=off -c full_page_writes=off >/dev/null &
  PG_START_PID=$!
fi

if [ ! -d "node_modules" ]; then
  echo "==> [Orbit TypeScript] Installing npm dependencies (npm ci)..."
  npm ci
fi

echo "==> [Orbit TypeScript] Running strict TypeScript compiler gate & production dist build in parallel..."
npm run lint &
PID_LINT=$!
npm run build &
PID_BUILD=$!
wait "${PID_LINT}"
wait "${PID_BUILD}"

if [ "${FAST}" = true ]; then
  echo "==> [Orbit TypeScript] Running fast verification (Architecture, Schema-per-Module, and Unit tests)..."
  npm test
else
  if [ -n "${PG_START_PID}" ]; then
    wait "${PG_START_PID}"
    PORT_MAPPING="$(docker port "${CONTAINER_NAME}" 5432/tcp | head -n 1)"
    HOST_PORT="${PORT_MAPPING##*:}"

    READY=false
    for _ in $(seq 1 150); do
      if docker exec "${CONTAINER_NAME}" pg_isready -U orbit -d orbit_test >/dev/null 2>&1; then
        READY=true
        break
      fi
      sleep 0.2
    done

    if [ "${READY}" != true ]; then
      echo "Timed out waiting for PostgreSQL container (${CONTAINER_NAME}) to become ready." >&2
      exit 1
    fi

    export ORBIT_TEST_DATABASE_URL="postgres://orbit:orbit@127.0.0.1:${HOST_PORT}/orbit_test"
    echo "==> [Orbit TypeScript] PostgreSQL 18 ready on 127.0.0.1:${HOST_PORT}"
  fi

  echo "==> [Orbit TypeScript] Running Architecture, Unit & PostgreSQL Integration tests with >= 90% line coverage gate..."
  npm run test:coverage
fi

echo "==> [Orbit TypeScript] ALL VERIFICATION GATES PASSED."
