param(
    [switch]$Fast,
    [switch]$SkipWeb,
    [switch]$Conformance,
    [ValidateSet("dotnet", "rust", "go", "typescript", "python", "java", "all")]
    [string]$Runtime = "dotnet"
)

$ErrorActionPreference = "Stop"
$PSNativeCommandUseErrorActionPreference = $true
$RepoRoot = Split-Path -Parent $PSScriptRoot
Push-Location $RepoRoot

try {
    $SelectedRuntimes = if ($Runtime -eq "all") {
        @("dotnet", "rust", "go", "typescript", "python", "java")
    } else {
        @($Runtime.ToLowerInvariant())
    }

    if ($SelectedRuntimes -contains "dotnet" -or $Conformance) {
        Write-Host "==> [.NET 11] Restoring & compiling Orbit.slnx (TreatWarningsAsErrors=true)..." -ForegroundColor Cyan
        dotnet build Orbit.slnx
    }

    if ($SelectedRuntimes -contains "dotnet") {
        Write-Host "==> [.NET 11] Running Architecture & Schema-per-Module Guardrails..." -ForegroundColor Cyan
        dotnet test tests/Orbit.ArchitectureTests/Orbit.ArchitectureTests.csproj --no-build

        Write-Host "==> [.NET 11] Running Domain & Channels Pub/Sub Unit Tests..." -ForegroundColor Cyan
        dotnet test tests/Orbit.UnitTests/Orbit.UnitTests.csproj --no-build

        if (-not $Fast) {
            Write-Host "==> [.NET 11] Running PostgreSQL Testcontainers Integration Tests..." -ForegroundColor Cyan
            dotnet test tests/Orbit.IntegrationTests/Orbit.IntegrationTests.csproj --no-build
        }
    }

    foreach ($lang in ($SelectedRuntimes | Where-Object { $_ -ne "dotnet" })) {
        $langVerify = Join-Path $RepoRoot "runtimes/$lang/verify.ps1"
        if (-not (Test-Path $langVerify)) {
            throw "Missing verification script for runtime '$lang' at $langVerify"
        }

        Write-Host "==> [$lang] Running Zero-Warning Build, Architecture/SQL Guardrails & Unit Tests..." -ForegroundColor Cyan
        & pwsh -NoProfile -File $langVerify
        if ($LASTEXITCODE -ne 0) {
            throw "Verification failed for runtime '$lang' (exit code $LASTEXITCODE)."
        }
    }

    Write-Host "==> [Polyglot SQL Gate] Auditing module SQL schema isolation across selected runtime(s)..." -ForegroundColor Cyan
    dotnet run scripts/PolyglotCli.cs -- audit-sql --runtime $Runtime

    if ($Conformance) {
        $confList = ($SelectedRuntimes -join ",")
        Write-Host "==> [Black-Box Conformance] Verifying runtime container(s) [$confList] against PostgreSQL 18..." -ForegroundColor Cyan
        $prevEnv = $env:ORBIT_CONFORMANCE_RUNTIMES
        try {
            $env:ORBIT_CONFORMANCE_RUNTIMES = $confList
            dotnet test tests/Orbit.ConformanceTests/Orbit.ConformanceTests.csproj --no-build --logger "console;verbosity=normal"
        }
        finally {
            $env:ORBIT_CONFORMANCE_RUNTIMES = $prevEnv
        }
    }

    if (-not $SkipWeb) {
        Write-Host "==> [Web UI] Verifying React + TailwindCSS Production Build..." -ForegroundColor Cyan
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
