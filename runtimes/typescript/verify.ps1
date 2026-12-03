$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Push-Location $ScriptDir

try {
    if (-not (Test-Path "node_modules")) {
        Write-Host "==> [Orbit TypeScript] Installing npm dependencies (npm ci)..." -ForegroundColor Cyan
        npm ci
        if ($LASTEXITCODE -ne 0) {
            throw "npm ci failed with exit code $LASTEXITCODE"
        }
    }

    Write-Host "==> [Orbit TypeScript] Running strict TypeScript compiler gate (zero errors/warnings)..." -ForegroundColor Cyan
    npm run lint
    if ($LASTEXITCODE -ne 0) {
        throw "TypeScript strict typecheck (npm run lint) failed with exit code $LASTEXITCODE"
    }

    Write-Host "==> [Orbit TypeScript] Building production dist output..." -ForegroundColor Cyan
    npm run build
    if ($LASTEXITCODE -ne 0) {
        throw "TypeScript build (npm run build) failed with exit code $LASTEXITCODE"
    }

    Write-Host "==> [Orbit TypeScript] Running Architecture, Schema-per-Module, and Unit tests..." -ForegroundColor Cyan
    npm test
    if ($LASTEXITCODE -ne 0) {
        throw "Test suite (npm test) failed with exit code $LASTEXITCODE"
    }

    Write-Host "==> [Orbit TypeScript] ALL VERIFICATION GATES PASSED." -ForegroundColor Green
}
finally {
    Pop-Location
}
