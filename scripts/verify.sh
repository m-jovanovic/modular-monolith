#!/usr/bin/env bash
set -euo pipefail

FAST=false
SKIP_WEB=false
INCLUDE_CLI=false
COVERAGE=false
CONFORMANCE=false
RUNTIME="dotnet"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --fast) FAST=true; shift ;;
    --skip-web) SKIP_WEB=true; shift ;;
    --include-cli) INCLUDE_CLI=true; shift ;;
    --coverage) COVERAGE=true; shift ;;
    --conformance) CONFORMANCE=true; shift ;;
    --runtime) RUNTIME="$2"; shift 2 ;;
    --runtime=*) RUNTIME="${1#*=}"; shift ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

DOTNET_COVERAGE_DIR=""
CLEANUP_DOTNET_COVERAGE_DIR=false
cleanup() {
  if [ "$CLEANUP_DOTNET_COVERAGE_DIR" = true ] && [ -n "$DOTNET_COVERAGE_DIR" ] && [ -d "$DOTNET_COVERAGE_DIR" ]; then
    rm -rf "$DOTNET_COVERAGE_DIR" || true
  fi
}
trap cleanup EXIT

if [ "$RUNTIME" = "all" ]; then
  RUNTIMES=("dotnet" "rust" "go" "typescript" "python" "java")
else
  RUNTIMES=("$RUNTIME")
fi

contains_dotnet=false
for r in "${RUNTIMES[@]}"; do
  if [ "$r" = "dotnet" ]; then contains_dotnet=true; fi
done

if [ "$contains_dotnet" = true ] || [ "$CONFORMANCE" = true ]; then
  echo "==> [.NET 11] Restoring & compiling Orbit.slnx (TreatWarningsAsErrors=true)..."
  dotnet build Orbit.slnx
fi

if [ "$contains_dotnet" = true ]; then
  echo "==> [.NET 11] Running Architecture & Schema-per-Module Guardrails..."
  dotnet test tests/Orbit.ArchitectureTests/Orbit.ArchitectureTests.csproj --no-build

  if [ "$FAST" = true ] && [ "$COVERAGE" = false ]; then
    echo "==> [.NET 11] Running Domain & Channels Pub/Sub Unit Tests (fast mode)..."
    dotnet test tests/Orbit.UnitTests/Orbit.UnitTests.csproj --no-build
  else
    if [ "$COVERAGE" = true ]; then
      DOTNET_COVERAGE_DIR="$REPO_ROOT/coverage"
      rm -rf "$DOTNET_COVERAGE_DIR"
    else
      DOTNET_COVERAGE_DIR="$REPO_ROOT/artifacts/coverage-dotnet-$$-$(date +%s)"
      CLEANUP_DOTNET_COVERAGE_DIR=true
    fi
    mkdir -p "$DOTNET_COVERAGE_DIR"

    echo "==> [.NET 11] Running Domain & Channels Pub/Sub Unit Tests with coverage..."
    dotnet test tests/Orbit.UnitTests/Orbit.UnitTests.csproj --no-build \
      --settings tests/coverage.runsettings \
      --collect:"XPlat Code Coverage" \
      --results-directory "$DOTNET_COVERAGE_DIR/unit"

    if [ "$FAST" = false ]; then
      echo "==> [.NET 11] Running PostgreSQL Testcontainers Integration Tests with coverage..."
      dotnet test tests/Orbit.IntegrationTests/Orbit.IntegrationTests.csproj --no-build \
        --settings tests/coverage.runsettings \
        --collect:"XPlat Code Coverage" \
        --results-directory "$DOTNET_COVERAGE_DIR/integration"

      echo "==> [.NET 11] Enforcing >= 90% merged line coverage gate..."
      dotnet run scripts/CheckDotNetCoverage.cs -- "$DOTNET_COVERAGE_DIR" --min 90
    fi
  fi
fi

for r in "${RUNTIMES[@]}"; do
  if [ "$r" != "dotnet" ]; then
    if [ "$FAST" = true ] && [ "$COVERAGE" = false ]; then
      echo "==> [$r] Running Fast Build, Architecture/SQL Guardrails & Unit Tests..."
      bash "$REPO_ROOT/runtimes/$r/verify.sh" --fast
    else
      echo "==> [$r] Running Zero-Warning Build, Architecture/SQL Guardrails, Unit + Integration Tests & >= 90% Coverage..."
      bash "$REPO_ROOT/runtimes/$r/verify.sh"
    fi
  fi
done

echo "==> [Polyglot SQL Gate] Auditing module SQL schema isolation across selected runtime(s)..."
dotnet run scripts/PolyglotCli.cs -- audit-sql --runtime "$RUNTIME"

if [ "$CONFORMANCE" = true ]; then
  CONF_LIST="$(IFS=,; echo "${RUNTIMES[*]}")"
  echo "==> [Black-Box Conformance] Verifying runtime container(s) [$CONF_LIST] against PostgreSQL 18..."
  ORBIT_CONFORMANCE_RUNTIMES="$CONF_LIST" dotnet test tests/Orbit.ConformanceTests/Orbit.ConformanceTests.csproj --no-build --logger "console;verbosity=normal"
fi

if [ "$SKIP_WEB" = false ]; then
  echo "==> [Web UI] Verifying React + TailwindCSS Tests (>= 90% Coverage) & Production Build..."
  (
    cd "$REPO_ROOT/src/Web"
    if [ ! -d "node_modules" ]; then
      npm ci
    fi
    if [ "$FAST" = false ] || [ "$COVERAGE" = true ]; then
      npm run test:coverage
    fi
    npm run build
  )
fi

if [ "$INCLUDE_CLI" = true ] || { [ "$RUNTIME" = "all" ] && [ "$SKIP_WEB" = false ]; }; then
  echo "==> [CLI] Verifying create-modular-monolith Tests (>= 90% Coverage)..."
  (
    cd "$REPO_ROOT/cli/create-modular-monolith"
    if [ "$FAST" = true ] && [ "$COVERAGE" = false ]; then
      npm test
    else
      npm run test:coverage
    fi
  )
fi

echo "All Orbit quality gates passed."
