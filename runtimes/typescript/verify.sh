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

CONTAINER_ID=""
cleanup() {
  if [ -n "${CONTAINER_ID}" ]; then
    echo "==> [Orbit TypeScript] Cleaning up ephemeral PostgreSQL container..."
    docker rm -f "${CONTAINER_ID}" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

if [ ! -d "node_modules" ]; then
  echo "==> [Orbit TypeScript] Installing npm dependencies (npm ci)..."
  npm ci
fi

echo "==> [Orbit TypeScript] Running strict TypeScript compiler gate (zero errors/warnings)..."
npm run lint

echo "==> [Orbit TypeScript] Building production dist output..."
npm run build

if [ "${FAST}" = true ]; then
  echo "==> [Orbit TypeScript] Running fast verification (Architecture, Schema-per-Module, and Unit tests)..."
  npm test
else
  if [ -z "${ORBIT_TEST_DATABASE_URL:-}" ]; then
    echo "==> [Orbit TypeScript] Starting ephemeral postgres:18-alpine container for integration & coverage tests..."
    CONTAINER_ID="$(docker run -d \
      -p 127.0.0.1::5432 \
      -e POSTGRES_DB=orbit_test \
      -e POSTGRES_USER=orbit \
      -e POSTGRES_PASSWORD=orbit \
      postgres:18-alpine)"

    PORT_MAPPING="$(docker port "${CONTAINER_ID}" 5432/tcp | head -n 1)"
    HOST_PORT="${PORT_MAPPING##*:}"

    READY=false
    for _ in $(seq 1 60); do
      if docker exec "${CONTAINER_ID}" pg_isready -U orbit -d orbit_test >/dev/null 2>&1; then
        READY=true
        break
      fi
      sleep 0.5
    done

    if [ "${READY}" != true ]; then
      echo "Timed out waiting for PostgreSQL container (${CONTAINER_ID}) to become ready." >&2
      exit 1
    fi

    export ORBIT_TEST_DATABASE_URL="postgres://orbit:orbit@127.0.0.1:${HOST_PORT}/orbit_test"
    echo "==> [Orbit TypeScript] PostgreSQL 18 ready on 127.0.0.1:${HOST_PORT}"
  fi

  echo "==> [Orbit TypeScript] Running Architecture, Unit & PostgreSQL Integration tests with >= 90% line coverage gate..."
  npm run test:coverage
fi

echo "==> [Orbit TypeScript] ALL VERIFICATION GATES PASSED."
