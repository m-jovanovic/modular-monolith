#!/usr/bin/env bash
set -euo pipefail

GO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if command -v go >/dev/null 2>&1; then
    cd "${GO_ROOT}"
    echo "==> Running local go vet ./..."
    go vet ./...
    echo "==> Running local go test -v ./..."
    go test -v ./...
else
    echo "==> Local 'go' toolchain not found; running verification inside golang:1.24-alpine container..."
    docker run --rm \
        -v "${GO_ROOT}:/workspace/runtimes/go" \
        -v orbit-go-cache:/go/pkg/mod \
        -w /workspace/runtimes/go \
        golang:1.24-alpine \
        sh -c "go vet ./... && go test -v ./..."
fi

echo "==> Orbit Go 1.24 verification gates passed!"
