#!/usr/bin/env pwsh
param(
    [switch]$Fast
)

$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$MountPath = $ScriptDir -replace '\\', '/'
$HasLocalMvn = $null -ne (Get-Command mvn -ErrorAction SilentlyContinue)

if ($Fast) {
    Write-Host "==> Orbit Java 27 Runtime Verification [FAST] (javac -Xlint:all -Werror + ArchUnit + Unit Tests)" -ForegroundColor Cyan

    if ($HasLocalMvn) {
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
        Write-Host "Local 'mvn' not found; executing inside Docker (maven:3.10.0-eclipse-temurin-27) with orbit-m2-cache..." -ForegroundColor DarkGray
        & docker run --rm `
            -v "${MountPath}:/workspace" `
            -v "orbit-m2-cache:/root/.m2" `
            -w /workspace `
            maven:3.10.0-eclipse-temurin-27 `
            mvn -B test
        if ($LASTEXITCODE -ne 0) {
            exit $LASTEXITCODE
        }
    }

    Write-Host "==> Orbit Java 27 fast verification passed with zero warnings!" -ForegroundColor Green
    exit 0
}

Write-Host "==> Orbit Java 27 Runtime Verification [FULL] (javac -Werror + ArchUnit + Unit + PostgreSQL Integration + JaCoCo >= 90%)" -ForegroundColor Cyan

$ExternalDbConfigured = (-not [string]::IsNullOrWhiteSpace($env:ORBIT_TEST_DATABASE_URL)) -or (-not [string]::IsNullOrWhiteSpace($env:SPRING_DATASOURCE_URL))
$Suffix = [Guid]::NewGuid().ToString("N").Substring(0, 8)
$PgContainer = "orbit-java-test-pg-$Suffix"
$NetName = "orbit-java-test-net-$Suffix"
$StartedPg = $false
$CreatedNet = $false

$PrevOrbitTestDbUrl = $env:ORBIT_TEST_DATABASE_URL
$PrevDatabaseUrl = $env:DATABASE_URL
$PrevSpringUrl = $env:SPRING_DATASOURCE_URL
$PrevSpringUser = $env:SPRING_DATASOURCE_USERNAME
$PrevSpringPass = $env:SPRING_DATASOURCE_PASSWORD

function Wait-PostgresReady {
    param([string]$ContainerName)
    for ($i = 0; $i -lt 60; $i++) {
        & docker exec $ContainerName pg_isready -U orbit -d orbit 2>$null | Out-Null
        if ($LASTEXITCODE -eq 0) {
            return
        }
        Start-Sleep -Milliseconds 500
    }
    throw "PostgreSQL container '$ContainerName' did not become ready in time."
}

$RunExitCode = 0
try {
    if ($HasLocalMvn) {
        if (-not $ExternalDbConfigured) {
            Write-Host "Starting ephemeral postgres:18-alpine container ($PgContainer)..." -ForegroundColor DarkGray
            & docker run -d --rm `
                --name $PgContainer `
                -e POSTGRES_USER=orbit `
                -e POSTGRES_PASSWORD=orbit_dev_password `
                -e POSTGRES_DB=orbit `
                -p 127.0.0.1:0:5432 `
                postgres:18-alpine | Out-Null
            if ($LASTEXITCODE -ne 0) {
                throw "Failed to start postgres:18-alpine container."
            }
            $StartedPg = $true
            Wait-PostgresReady -ContainerName $PgContainer

            $PortMapping = (& docker port $PgContainer 5432/tcp | Select-Object -First 1).Trim()
            if ([string]::IsNullOrWhiteSpace($PortMapping) -or ($PortMapping -notmatch ':(\d+)$')) {
                throw "Failed to determine mapped host port for '$PgContainer' (got '$PortMapping')."
            }
            $HostPort = $Matches[1]
            $env:ORBIT_TEST_DATABASE_URL = "postgres://orbit:orbit_dev_password@127.0.0.1:$HostPort/orbit"
            $env:DATABASE_URL = $env:ORBIT_TEST_DATABASE_URL
            $env:SPRING_DATASOURCE_URL = "jdbc:postgresql://127.0.0.1:$HostPort/orbit"
            $env:SPRING_DATASOURCE_USERNAME = "orbit"
            $env:SPRING_DATASOURCE_PASSWORD = "orbit_dev_password"
        }

        Push-Location $ScriptDir
        try {
            & mvn -B verify
            $RunExitCode = $LASTEXITCODE
        }
        finally {
            Pop-Location
        }
    }
    else {
        Write-Host "Local 'mvn' not found; executing inside Docker (maven:3.10.0-eclipse-temurin-27) with orbit-m2-cache..." -ForegroundColor DarkGray
        if (-not $ExternalDbConfigured) {
            & docker network create $NetName | Out-Null
            if ($LASTEXITCODE -ne 0) {
                throw "Failed to create ephemeral Docker network '$NetName'."
            }
            $CreatedNet = $true

            Write-Host "Starting ephemeral postgres:18-alpine container ($PgContainer) on network '$NetName'..." -ForegroundColor DarkGray
            & docker run -d --rm `
                --name $PgContainer `
                --network $NetName `
                --network-alias postgres `
                -e POSTGRES_USER=orbit `
                -e POSTGRES_PASSWORD=orbit_dev_password `
                -e POSTGRES_DB=orbit `
                postgres:18-alpine | Out-Null
            if ($LASTEXITCODE -ne 0) {
                throw "Failed to start postgres:18-alpine container."
            }
            $StartedPg = $true
            Wait-PostgresReady -ContainerName $PgContainer

            & docker run --rm `
                --network $NetName `
                -v "${MountPath}:/workspace" `
                -v "orbit-m2-cache:/root/.m2" `
                -w /workspace `
                -e "ORBIT_TEST_DATABASE_URL=postgres://orbit:orbit_dev_password@postgres:5432/orbit" `
                -e "DATABASE_URL=postgres://orbit:orbit_dev_password@postgres:5432/orbit" `
                -e "SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/orbit" `
                -e "SPRING_DATASOURCE_USERNAME=orbit" `
                -e "SPRING_DATASOURCE_PASSWORD=orbit_dev_password" `
                maven:3.10.0-eclipse-temurin-27 `
                mvn -B verify
            $RunExitCode = $LASTEXITCODE
        }
        else {
            $DockerEnvArgs = @()
            foreach ($name in @("ORBIT_TEST_DATABASE_URL", "DATABASE_URL", "SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_USERNAME", "SPRING_DATASOURCE_PASSWORD")) {
                $val = [Environment]::GetEnvironmentVariable($name)
                if (-not [string]::IsNullOrWhiteSpace($val)) {
                    $DockerEnvArgs += "-e"
                    $DockerEnvArgs += "$name=$val"
                }
            }
            & docker run --rm `
                --add-host=host.docker.internal:host-gateway `
                @DockerEnvArgs `
                -v "${MountPath}:/workspace" `
                -v "orbit-m2-cache:/root/.m2" `
                -w /workspace `
                maven:3.10.0-eclipse-temurin-27 `
                mvn -B verify
            $RunExitCode = $LASTEXITCODE
        }
    }
}
finally {
    if ($StartedPg) {
        & docker rm -f $PgContainer 2>$null | Out-Null
    }
    if ($CreatedNet) {
        & docker network rm $NetName 2>$null | Out-Null
    }
    $env:ORBIT_TEST_DATABASE_URL = $PrevOrbitTestDbUrl
    $env:DATABASE_URL = $PrevDatabaseUrl
    $env:SPRING_DATASOURCE_URL = $PrevSpringUrl
    $env:SPRING_DATASOURCE_USERNAME = $PrevSpringUser
    $env:SPRING_DATASOURCE_PASSWORD = $PrevSpringPass
}

if ($RunExitCode -ne 0) {
    exit $RunExitCode
}

Write-Host "==> Orbit Java 27 full verification passed with zero warnings and >= 90% JaCoCo line coverage!" -ForegroundColor Green
