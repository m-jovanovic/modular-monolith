#!/usr/bin/env pwsh
param(
    [switch]$Fast
)

$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$MountPath = $ScriptDir -replace '\\', '/'
$HasLocalMvn = $null -ne (Get-Command mvn -ErrorAction SilentlyContinue)

if ($Fast) {
    Write-Host "==> Java 27 Runtime Verification [FAST] (javac -Xlint:all -Werror + ArchUnit + Unit Tests)" -ForegroundColor Cyan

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
        Write-Host "Local 'mvn' not found; executing inside Docker (maven:3.10.0-eclipse-temurin-27) with modular-monolith-m2-cache..." -ForegroundColor DarkGray
        & docker run --rm `
            -v "${MountPath}:/workspace" `
            -v "modular-monolith-m2-cache:/root/.m2" `
            -w /workspace `
            maven:3.10.0-eclipse-temurin-27 `
            mvn -B test
        if ($LASTEXITCODE -ne 0) {
            exit $LASTEXITCODE
        }
    }

    Write-Host "==> Java 27 fast verification passed with zero warnings!" -ForegroundColor Green
    exit 0
}

Write-Host "==> Java 27 Runtime Verification [FULL] (javac -Werror + ArchUnit + Unit + PostgreSQL Integration + JaCoCo line coverage gate)" -ForegroundColor Cyan

$ExternalDbConfigured = (-not [string]::IsNullOrWhiteSpace($env:APP_TEST_DATABASE_URL)) -or (-not [string]::IsNullOrWhiteSpace($env:SPRING_DATASOURCE_URL))
$Suffix = [Guid]::NewGuid().ToString("N").Substring(0, 8)
$PgContainer = "modular-monolith-java-test-pg-$Suffix"
$NetName = "modular-monolith-java-test-net-$Suffix"
$StartedPg = $false
$CreatedNet = $false
$RabbitContainer = "modular-monolith-java-test-rmq-$Suffix"
$StartedRabbit = $false
$PrevRabbitUrl = $env:APP_TEST_RABBITMQ_URL

$PrevAppTestDbUrl = $env:APP_TEST_DATABASE_URL
$PrevDatabaseUrl = $env:DATABASE_URL
$PrevSpringUrl = $env:SPRING_DATASOURCE_URL
$PrevSpringUser = $env:SPRING_DATASOURCE_USERNAME
$PrevSpringPass = $env:SPRING_DATASOURCE_PASSWORD

function Wait-PostgresReady {
    param([string]$ContainerName)
    for ($i = 0; $i -lt 60; $i++) {
        & docker exec $ContainerName pg_isready -U modular_monolith -d modular_monolith 2>$null | Out-Null
        if ($LASTEXITCODE -eq 0) {
            return
        }
        Start-Sleep -Milliseconds 500
    }
    throw "PostgreSQL container '$ContainerName' did not become ready in time."
}

$RunExitCode = 0
try {
    $NetworkArgs = @()
    if (-not $HasLocalMvn -and (-not $ExternalDbConfigured -or [string]::IsNullOrWhiteSpace($PrevRabbitUrl))) {
        & docker network create $NetName | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Failed to create ephemeral Docker network '$NetName'."
        }
        $CreatedNet = $true
        $NetworkArgs = @("--network", $NetName)
    }

    if ([string]::IsNullOrWhiteSpace($PrevRabbitUrl)) {
        Write-Host "Starting ephemeral RabbitMQ container ($RabbitContainer)..." -ForegroundColor DarkGray
        $RabbitArgs = if ($HasLocalMvn) { @("-p", "127.0.0.1:0:5672") } else { @("--network-alias", "rabbitmq") }
        & docker run -d --rm --name $RabbitContainer @NetworkArgs @RabbitArgs rabbitmq:4.2-alpine | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Failed to start rabbitmq:4.2-alpine container."
        }
        $StartedRabbit = $true
        # Wait for AMQP without invoking Erlang as root while RabbitMQ is still creating its cookie.
        $Deadline = [DateTime]::UtcNow.AddMinutes(2)
        while (-not (& docker logs $RabbitContainer 2>&1 | Select-String -SimpleMatch "Server startup complete")) {
            if ($LASTEXITCODE -ne 0 -or [DateTime]::UtcNow -ge $Deadline) {
                throw "RabbitMQ container '$RabbitContainer' did not become ready in time."
            }
            Start-Sleep -Milliseconds 500
        }
        if ($HasLocalMvn) {
            $RabbitPort = & docker port $RabbitContainer 5672/tcp | Select-Object -First 1
            if ($RabbitPort -notmatch ':(\d+)$') {
                throw "Failed to determine mapped port for '$RabbitContainer'."
            }
            $env:APP_TEST_RABBITMQ_URL = "amqp://guest:guest@127.0.0.1:$($Matches[1])/"
        }
        else {
            $env:APP_TEST_RABBITMQ_URL = "amqp://guest:guest@rabbitmq:5672/"
        }
    }

    if ($HasLocalMvn) {
        if (-not $ExternalDbConfigured) {
            Write-Host "Starting ephemeral postgres:18-alpine container ($PgContainer)..." -ForegroundColor DarkGray
            & docker run -d --rm `
                --name $PgContainer `
                -e POSTGRES_USER=modular_monolith `
                -e POSTGRES_PASSWORD=modular_monolith_dev_password `
                -e POSTGRES_DB=modular_monolith `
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
            $env:APP_TEST_DATABASE_URL = "postgres://modular_monolith:modular_monolith_dev_password@127.0.0.1:$HostPort/modular_monolith"
            $env:DATABASE_URL = $env:APP_TEST_DATABASE_URL
            $env:SPRING_DATASOURCE_URL = "jdbc:postgresql://127.0.0.1:$HostPort/modular_monolith"
            $env:SPRING_DATASOURCE_USERNAME = "modular_monolith"
            $env:SPRING_DATASOURCE_PASSWORD = "modular_monolith_dev_password"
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
        Write-Host "Local 'mvn' not found; executing inside Docker (maven:3.10.0-eclipse-temurin-27) with modular-monolith-m2-cache..." -ForegroundColor DarkGray
        if (-not $ExternalDbConfigured) {
            Write-Host "Starting ephemeral postgres:18-alpine container ($PgContainer) on network '$NetName'..." -ForegroundColor DarkGray
            & docker run -d --rm `
                --name $PgContainer `
                --network $NetName `
                --network-alias postgres `
                -e POSTGRES_USER=modular_monolith `
                -e POSTGRES_PASSWORD=modular_monolith_dev_password `
                -e POSTGRES_DB=modular_monolith `
                postgres:18-alpine | Out-Null
            if ($LASTEXITCODE -ne 0) {
                throw "Failed to start postgres:18-alpine container."
            }
            $StartedPg = $true
            Wait-PostgresReady -ContainerName $PgContainer

            & docker run --rm `
                --network $NetName `
                -v "${MountPath}:/workspace" `
                -v "modular-monolith-m2-cache:/root/.m2" `
                -w /workspace `
                -e APP_TEST_RABBITMQ_URL `
                -e "APP_TEST_DATABASE_URL=postgres://modular_monolith:modular_monolith_dev_password@postgres:5432/modular_monolith" `
                -e "DATABASE_URL=postgres://modular_monolith:modular_monolith_dev_password@postgres:5432/modular_monolith" `
                -e "SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/modular_monolith" `
                -e "SPRING_DATASOURCE_USERNAME=modular_monolith" `
                -e "SPRING_DATASOURCE_PASSWORD=modular_monolith_dev_password" `
                maven:3.10.0-eclipse-temurin-27 `
                mvn -B verify
            $RunExitCode = $LASTEXITCODE
        }
        else {
            $DockerEnvArgs = @()
            foreach ($name in @("APP_TEST_DATABASE_URL", "DATABASE_URL", "SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_USERNAME", "SPRING_DATASOURCE_PASSWORD")) {
                $val = [Environment]::GetEnvironmentVariable($name)
                if (-not [string]::IsNullOrWhiteSpace($val)) {
                    $DockerEnvArgs += "-e"
                    $DockerEnvArgs += "$name=$val"
                }
            }
            & docker run --rm `
                --add-host=host.docker.internal:host-gateway `
                @NetworkArgs `
                -e APP_TEST_RABBITMQ_URL `
                @DockerEnvArgs `
                -v "${MountPath}:/workspace" `
                -v "modular-monolith-m2-cache:/root/.m2" `
                -w /workspace `
                maven:3.10.0-eclipse-temurin-27 `
                mvn -B verify
            $RunExitCode = $LASTEXITCODE
        }
    }
}
finally {
    $env:APP_TEST_RABBITMQ_URL = $PrevRabbitUrl
    if ($StartedRabbit) {
        & docker rm -f $RabbitContainer 2>$null | Out-Null
    }
    if ($StartedPg) {
        & docker rm -f $PgContainer 2>$null | Out-Null
    }
    if ($CreatedNet) {
        & docker network rm $NetName 2>$null | Out-Null
    }
    $env:APP_TEST_DATABASE_URL = $PrevAppTestDbUrl
    $env:DATABASE_URL = $PrevDatabaseUrl
    $env:SPRING_DATASOURCE_URL = $PrevSpringUrl
    $env:SPRING_DATASOURCE_USERNAME = $PrevSpringUser
    $env:SPRING_DATASOURCE_PASSWORD = $PrevSpringPass
}

if ($RunExitCode -ne 0) {
    exit $RunExitCode
}

Write-Host "==> Java 27 full verification passed with zero warnings and the JaCoCo line coverage gate (coverage.minimum in pom.xml)!" -ForegroundColor Green
