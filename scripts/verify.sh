#!/usr/bin/env bash
set -euo pipefail

FAST=false
SKIP_WEB=false

for arg in "$@"; do
  case "$arg" in
    --fast) FAST=true ;;
    --skip-web) SKIP_WEB=true ;;
  esac
done

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

echo "==> 1. Restoring & compiling Orbit.slnx (TreatWarningsAsErrors=true)..."
dotnet build Orbit.slnx

echo "==> 2. Running Architecture & Schema-per-Module Guardrails..."
dotnet test tests/Orbit.ArchitectureTests/Orbit.ArchitectureTests.csproj --no-build

echo "==> 3. Running Domain & Channels Pub/Sub Unit Tests..."
dotnet test tests/Orbit.UnitTests/Orbit.UnitTests.csproj --no-build

if [ "$FAST" = false ]; then
  echo "==> 4. Running PostgreSQL Testcontainers Integration Tests..."
  dotnet test tests/Orbit.IntegrationTests/Orbit.IntegrationTests.csproj --no-build
fi

if [ "$SKIP_WEB" = false ]; then
  echo "==> 5. Verifying React + TailwindCSS Production Build..."
  cd "$REPO_ROOT/src/Web"
  if [ ! -d "node_modules" ]; then
    npm ci
  fi
  npm run build
fi

echo "All Orbit quality gates passed."
