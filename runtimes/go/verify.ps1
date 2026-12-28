#!/usr/bin/env pwsh
param(
    [switch]$Fast
)

$ErrorActionPreference = "Stop"

$GoRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$MinCoverage = 95.0
$HasLocalGo = [bool](Get-Command go -ErrorAction SilentlyContinue)

if ($Fast) {
    if ($HasLocalGo) {
        Push-Location $GoRoot
        try {
            Write-Host "==> Running local go vet ./... (fast mode)"
            go vet ./...
            if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

            Write-Host "==> Running local go test -v ./... (fast mode)"
            go test -v ./...
            if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        } finally {
            Pop-Location
        }
    } else {
        Write-Host "==> Local 'go' toolchain not found; running fast verification inside golang:1.27-alpine container..."
        docker run --rm `
            -v "${GoRoot}:/workspace/runtimes/go" `
            -v modular-monolith-go-cache:/go/pkg/mod `
            -w /workspace/runtimes/go `
            golang:1.27-alpine `
            sh -c "go vet ./... && go test -v ./..."
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }

    Write-Host "==> Go 1.27 fast verification gates passed!"
    exit 0
}

# Full verification uses the race detector, which requires cgo.
$HasLocalGo = $HasLocalGo -and (go env CGO_ENABLED) -eq "1"
$RunId = [guid]::NewGuid().ToString("N").Substring(0, 8)
$PgContainer = ""
$RabbitContainer = ""
$DockerNet = ""
$CoverageFile = Join-Path $GoRoot "coverage-$RunId.out"
$PrevDbUrl = $env:APP_TEST_DATABASE_URL
$PrevRabbitUrl = $env:APP_TEST_RABBITMQ_URL

function Wait-ForPostgresReady([string]$ContainerName) {
    Write-Host "==> Waiting for PostgreSQL container '$ContainerName' to become ready..."
    for ($i = 0; $i -lt 60; $i++) {
        docker exec $ContainerName pg_isready -h 127.0.0.1 -U modular_monolith -d modular_monolith_test *> $null
        if ($LASTEXITCODE -eq 0) {
            return
        }
        Start-Sleep -Milliseconds 500
    }
    throw "PostgreSQL container '$ContainerName' did not become ready in time."
}

function Wait-ForRabbitMQReady([string]$ContainerName) {
    Write-Host "==> Waiting for RabbitMQ container '$ContainerName' to become ready..."
    for ($i = 0; $i -lt 300; $i++) {
        # Not `docker exec rabbitmq-diagnostics`: run as root before the broker is up, it creates the Erlang
        # cookie the broker then cannot read, and the broker exits.
        if (docker logs $ContainerName 2>&1 | Select-String -SimpleMatch -Quiet "Server startup complete") {
            return
        }
        Start-Sleep -Milliseconds 500
    }
    throw "RabbitMQ container '$ContainerName' did not become ready in time."
}

try {
    $StartPostgres = [string]::IsNullOrWhiteSpace($PrevDbUrl)
    $StartRabbit = [string]::IsNullOrWhiteSpace($PrevRabbitUrl)
    if (!$HasLocalGo -and ($StartPostgres -or $StartRabbit)) {
        $DockerNet = "modular-monolith-go-net-$RunId"
        docker network create $DockerNet *> $null
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }

    if ($StartRabbit) {
        $RabbitContainer = "modular-monolith-go-rmq-$RunId"
        $Binding = if ($HasLocalGo) { "-p", "127.0.0.1::5672" } else { "--network", $DockerNet }
        docker run -d --name $RabbitContainer @Binding rabbitmq:4.4-alpine *> $null
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
    if ($StartPostgres) {
        $PgContainer = "modular-monolith-go-pg-$RunId"
        $Binding = if ($HasLocalGo) { "-p", "127.0.0.1::5432" } else { "--network", $DockerNet }
        docker run -d --name $PgContainer @Binding `
            -e POSTGRES_USER=modular_monolith `
            -e POSTGRES_PASSWORD=modular_monolith_test_password `
            -e POSTGRES_DB=modular_monolith_test `
            postgres:18-alpine `
            postgres -c fsync=off -c synchronous_commit=off -c full_page_writes=off -c max_connections=1000 *> $null
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

        Wait-ForPostgresReady $PgContainer
        $Address = if ($HasLocalGo) { docker port $PgContainer 5432/tcp | Select-Object -First 1 } else { "${PgContainer}:5432" }
        $env:APP_TEST_DATABASE_URL = "postgres://modular_monolith:modular_monolith_test_password@$Address/modular_monolith_test?sslmode=disable"
    }
    if ($StartRabbit) {
        Wait-ForRabbitMQReady $RabbitContainer
        $Address = if ($HasLocalGo) { docker port $RabbitContainer 5672/tcp | Select-Object -First 1 } else { "${RabbitContainer}:5672" }
        $env:APP_TEST_RABBITMQ_URL = "amqp://guest:guest@$Address/"
    }

    if ($HasLocalGo) {
        Push-Location $GoRoot
        try {
            Write-Host "==> Running local go vet ./..."
            go vet ./...
            if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

            Write-Host "==> Running local go test with coverage (unit + PostgreSQL + RabbitMQ integration)..."
            go test -race -count=1 -parallel 12 "-coverprofile=$CoverageFile" -coverpkg=./internal/... ./...
            if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

            $CoverOutput = go tool cover "-func=$CoverageFile"
            if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
            $CoverOutput | ForEach-Object { Write-Host $_ }

            $TotalLine = $CoverOutput | Where-Object { $_ -match '^total:' } | Select-Object -Last 1
            if (-not $TotalLine -or $TotalLine -notmatch '([0-9]+(?:\.[0-9]+)?)%') {
                throw "Failed to parse total statement coverage from 'go tool cover'."
            }
            $TotalPct = [double]::Parse($Matches[1], [System.Globalization.CultureInfo]::InvariantCulture)
            if ($TotalPct -lt $MinCoverage) {
                throw ("Statement coverage {0:F1}% is below the required minimum of {1:F1}%." -f $TotalPct, $MinCoverage)
            }
            Write-Host ("==> Go statement coverage gate passed: {0:F1}% >= {1:F1}%" -f $TotalPct, $MinCoverage)
        } finally {
            Pop-Location
        }
    } else {
        Write-Host "==> Local Go with cgo unavailable; running full verification with coverage inside golang:1.27-bookworm..."
        # A database or broker on this machine is reached as host.docker.internal; the ephemeral ones share a network.
        $DockerArgs = @("run", "--rm", "--add-host=host.docker.internal:host-gateway")
        $env:APP_TEST_DATABASE_URL = $env:APP_TEST_DATABASE_URL -replace "127\.0\.0\.1|localhost", "host.docker.internal"
        $env:APP_TEST_RABBITMQ_URL = $env:APP_TEST_RABBITMQ_URL -replace "127\.0\.0\.1|localhost", "host.docker.internal"
        if ($DockerNet) {
            $DockerArgs += @("--network", $DockerNet)
        }

        $ContainerCmd = @'
set -eu
go vet ./...
go test -race -count=1 -parallel 12 -coverprofile=/tmp/coverage.out -coverpkg=./internal/... ./...
REPORT=$(go tool cover -func=/tmp/coverage.out)
printf "%s\n" "$REPORT"
TOTAL=$(printf "%s\n" "$REPORT" | awk '/^total:/ { gsub(/%/, "", $NF); print $NF }')
echo "==> Go total statement coverage: ${TOTAL}%"
awk -v t="$TOTAL" -v min="$MIN_COVERAGE" 'BEGIN { exit (t + 0 < min + 0) ? 1 : 0 }' || {
  echo "ERROR: Go statement coverage ${TOTAL}% is below the required ${MIN_COVERAGE}% threshold!" >&2
  exit 1
}
'@

        $DockerArgs += @(
            "-e", "APP_TEST_DATABASE_URL",
            "-e", "APP_TEST_RABBITMQ_URL",
            "-e", "APP_TEST_EVENT_BUS",
            "-e", "MIN_COVERAGE=$MinCoverage",
            "-v", "${GoRoot}:/workspace/runtimes/go",
            "-v", "modular-monolith-go-cache:/go/pkg/mod",
            "-w", "/workspace/runtimes/go",
            "golang:1.27-bookworm",
            "sh", "-c", ($ContainerCmd -replace "`r", "")
        )

        & docker @DockerArgs
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
} finally {
    $env:APP_TEST_DATABASE_URL = $PrevDbUrl
    $env:APP_TEST_RABBITMQ_URL = $PrevRabbitUrl
    if ($RabbitContainer) {
        docker rm -f $RabbitContainer *> $null
    }
    if (Test-Path $CoverageFile) {
        Remove-Item -Force $CoverageFile -ErrorAction SilentlyContinue
    }
    if ($PgContainer) {
        docker rm -f $PgContainer *> $null
    }
    if ($DockerNet) {
        docker network rm $DockerNet *> $null
    }
}

Write-Host "==> Go 1.27 verification gates passed!"
