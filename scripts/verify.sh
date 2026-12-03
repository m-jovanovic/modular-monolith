#!/usr/bin/env bash
set -euo pipefail

FAST=false
SKIP_WEB=false
CONFORMANCE=false
RUNTIME="dotnet"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --fast) FAST=true; shift ;;
    --skip-web) SKIP_WEB=true; shift ;;
    --conformance) CONFORMANCE=true; shift ;;
    --runtime) RUNTIME="$2"; shift 2 ;;
    --runtime=*) RUNTIME="${1#*=}"; shift ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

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

  echo "==> [.NET 11] Running Domain & Channels Pub/Sub Unit Tests..."
  dotnet test tests/Orbit.UnitTests/Orbit.UnitTests.csproj --no-build

  if [ "$FAST" = false ]; then
    echo "==> [.NET 11] Running PostgreSQL Testcontainers Integration Tests..."
    dotnet test tests/Orbit.IntegrationTests/Orbit.IntegrationTests.csproj --no-build
  fi
fi

for r in "${RUNTIMES[@]}"; do
  if [ "$r" != "dotnet" ]; then
    echo "==> [$r] Running Zero-Warning Build, Architecture/SQL Guardrails & Unit Tests..."
    bash "$REPO_ROOT/runtimes/$r/verify.sh"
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
  echo "==> [Web UI] Verifying React + TailwindCSS Production Build..."
  cd "$REPO_ROOT/src/Web"
  if [ ! -d "node_modules" ]; then
    npm ci
  fi
  npm run build
fi

echo "All Orbit quality gates passed."
