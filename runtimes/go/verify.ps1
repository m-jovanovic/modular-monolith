#!/usr/bin/env pwsh
$ErrorActionPreference = "Stop"

$GoRoot = Split-Path -Parent $MyInvocation.MyCommand.Path

if (Get-Command go -ErrorAction SilentlyContinue) {
    Push-Location $GoRoot
    try {
        Write-Host "==> Running local go vet ./..."
        go vet ./...
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

        Write-Host "==> Running local go test -v ./..."
        go test -v ./...
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    } finally {
        Pop-Location
    }
} else {
    Write-Host "==> Local 'go' toolchain not found; running verification inside golang:1.24-alpine container..."
    docker run --rm `
        -v "${GoRoot}:/workspace/runtimes/go" `
        -v orbit-go-cache:/go/pkg/mod `
        -w /workspace/runtimes/go `
        golang:1.24-alpine `
        sh -c "go vet ./... && go test -v ./..."
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

Write-Host "==> Orbit Go 1.24 verification gates passed!"
