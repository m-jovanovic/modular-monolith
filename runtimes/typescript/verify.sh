#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "${SCRIPT_DIR}"

echo "==> [Orbit TypeScript] Running strict TypeScript compiler gate (zero errors/warnings)..."
npm run lint

echo "==> [Orbit TypeScript] Building production dist output..."
npm run build

echo "==> [Orbit TypeScript] Running Architecture, Schema-per-Module, and Unit tests..."
npm test

echo "==> [Orbit TypeScript] ALL VERIFICATION GATES PASSED."
