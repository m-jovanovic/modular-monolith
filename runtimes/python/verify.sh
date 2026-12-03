#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

cleanup() {
    find "$SCRIPT_DIR" -type d -name "__pycache__" -exec rm -rf {} + 2>/dev/null || true
}
trap cleanup EXIT

export PYTHONDONTWRITEBYTECODE=1

echo "==> [1/3] Compiling Orbit Python modules & tests..."
python3 -m compileall -q orbit tests 2>/dev/null || python -m compileall -q orbit tests

if command -v ruff >/dev/null 2>&1; then
    echo "==> [2/3] Running ruff linter (zero-warning gate)..."
    ruff check orbit tests
elif [ -x ".venv/bin/ruff" ]; then
    echo "==> [2/3] Running .venv ruff linter (zero-warning gate)..."
    .venv/bin/ruff check orbit tests
else
    echo "==> [2/3] ruff not in host PATH (enforced inside Dockerfile verify stage)."
fi

echo "==> [3/3] Running AST Architecture, SQL Schema & Unit Tests..."
if command -v python3 >/dev/null 2>&1; then
    python3 -B -m unittest discover -s tests -v
else
    python -B -m unittest discover -s tests -v
fi

echo "Orbit Python runtime verification PASSED."
