param(
    [switch]$Fast,
    [switch]$SkipWeb
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
Push-Location $RepoRoot

try {
    Write-Host "==> 1. Restoring & compiling Orbit.slnx (TreatWarningsAsErrors=true)..." -ForegroundColor Cyan
    dotnet build Orbit.slnx

    Write-Host "==> 2. Running Architecture & Schema-per-Module Guardrails..." -ForegroundColor Cyan
    dotnet test tests/Orbit.ArchitectureTests/Orbit.ArchitectureTests.csproj --no-build

    Write-Host "==> 3. Running Domain & Channels Pub/Sub Unit Tests..." -ForegroundColor Cyan
    dotnet test tests/Orbit.UnitTests/Orbit.UnitTests.csproj --no-build

    if (-not $Fast) {
        Write-Host "==> 4. Running PostgreSQL Testcontainers Integration Tests..." -ForegroundColor Cyan
        dotnet test tests/Orbit.IntegrationTests/Orbit.IntegrationTests.csproj --no-build
    }

    if (-not $SkipWeb) {
        Write-Host "==> 5. Verifying React + TailwindCSS Production Build..." -ForegroundColor Cyan
        Push-Location (Join-Path $RepoRoot "src/Web")
        try {
            if (-not (Test-Path "node_modules")) {
                npm ci
            }
            npm run build
        }
        finally {
            Pop-Location
        }
    }

    Write-Host "`nAll Orbit quality gates passed." -ForegroundColor Green
}
finally {
    Pop-Location
}
