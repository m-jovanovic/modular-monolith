#!/usr/bin/env pwsh
param(
    [switch]$Fast
)

$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path

Write-Host "==> Orbit Java 21 Runtime Verification (javac -Xlint:all -Werror + ArchUnit + JUnit 5)" -ForegroundColor Cyan

if (Get-Command mvn -ErrorAction SilentlyContinue) {
    Push-Location $ScriptDir
    try {
        & mvn -B test
        if ($LASTEXITCODE -ne 0) {
            exit $LASTEXITCODE
        }
    }
    finally {
        Pop-Location
    }
}
else {
    Write-Host "Local 'mvn' not found; executing inside Docker (maven:3.9-eclipse-temurin-21) with orbit-m2-cache..." -ForegroundColor DarkGray
    $MountPath = $ScriptDir -replace '\\', '/'
    & docker run --rm `
        -v "${MountPath}:/workspace" `
        -v "orbit-m2-cache:/root/.m2" `
        -w /workspace `
        maven:3.9-eclipse-temurin-21 `
        mvn -B test
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }
}

Write-Host "==> Orbit Java 21 verification passed with zero warnings!" -ForegroundColor Green
