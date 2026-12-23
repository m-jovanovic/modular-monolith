param(
    [switch]$Fast
)

$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Push-Location $ScriptDir

$PgContainer = $null
$RabbitContainer = $null
$DockerNetwork = $null
$OwnedDbUrl = $false
$OwnedRabbitUrl = $false
$PreviousDbUrl = $env:APP_TEST_DATABASE_URL

function Find-Python {
    if (Test-Path ".venv/Scripts/python.exe") {
        return (Resolve-Path ".venv/Scripts/python.exe").Path
    }
    if (Get-Command python -ErrorAction SilentlyContinue) {
        return "python"
    }
    if (Get-Command python3 -ErrorAction SilentlyContinue) {
        return "python3"
    }
    if (Get-Command py -ErrorAction SilentlyContinue) {
        return "py"
    }
    return $null
}

function Find-Ruff {
    if (Test-Path ".venv/Scripts/ruff.exe") {
        return (Resolve-Path ".venv/Scripts/ruff.exe").Path
    }
    if (Get-Command ruff -ErrorAction SilentlyContinue) {
        return "ruff"
    }
    return $null
}

function Wait-PostgresReady {
    param([string]$ContainerName)
    for ($i = 0; $i -lt 60; $i++) {
        & docker exec $ContainerName pg_isready -h 127.0.0.1 -U modular_monolith -d modular_monolith_test *> $null
        if ($LASTEXITCODE -eq 0) {
            return
        }
        Start-Sleep -Milliseconds 500
    }
    throw "PostgreSQL container '$ContainerName' did not become ready in time."
}

function Wait-RabbitMQReady {
    param([string]$ContainerName)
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
    $env:PYTHONDONTWRITEBYTECODE = "1"
    $PythonBin = Find-Python
    $RuffBin = Find-Ruff

    if ($Fast) {
        $HasLocalFastDeps = $false
        if ($PythonBin) {
            & $PythonBin -c "import argon2, fastapi, jwt, psycopg, httpx" *> $null
            if ($LASTEXITCODE -eq 0) {
                $HasLocalFastDeps = $true
            }
        }

        if ($HasLocalFastDeps) {
            Write-Host "==> [1/3] Compiling Python modules & tests (fast mode)..."
            & $PythonBin -m compileall -q modular_monolith tests
            if ($LASTEXITCODE -ne 0) { throw "Bytecode compilation failed." }

            if ($RuffBin) {
                Write-Host "==> [2/3] Running ruff linter (zero-warning gate)..."
                & $RuffBin check modular_monolith tests
                if ($LASTEXITCODE -ne 0) { throw "Ruff lint check failed." }
            } else {
                Write-Host "==> [2/3] ruff not in host PATH (enforced in full mode & Dockerfile verify stage)."
            }

            Write-Host "==> [3/3] Running AST Architecture, SQL Schema & Unit Tests (fast mode)..."
            & $PythonBin -B -m unittest discover -s tests -v
            if ($LASTEXITCODE -ne 0) { throw "Unit or Architecture tests failed." }
        } else {
            if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
                throw "Local Python lacks runtime/test dependencies and Docker is not available."
            }

            Write-Host "==> Local Python lacks full dependencies; running fast verification inside python:3.15-slim container..."
            $FastContainerScript = @'
set -euo pipefail
VENV="/opt/modular-monolith-venv"
STAMP="$VENV/.pyproject.sha256"
HASH="$(python -V 2>&1)-$(sha256sum /workspace/pyproject.toml | awk '{print $1}')"

if [ ! -x "$VENV/bin/python" ] || [ ! -f "$STAMP" ] || [ "$(cat "$STAMP")" != "$HASH" ] || ! "$VENV/bin/python" -m pip --version >/dev/null 2>&1 || ! "$VENV/bin/python" -c "import argon2, fastapi, jwt, psycopg, coverage, httpx" 2>/dev/null || [ ! -x "$VENV/bin/ruff" ]; then
    echo "==> Provisioning cached Python 3.15 test environment in volume modular-monolith-python-venv..."
    if ! "$VENV/bin/python" -m pip --version >/dev/null 2>&1; then
        find "$VENV" -mindepth 1 -delete
        python -m venv "$VENV"
    fi
    DEPS="$(python -c "import pathlib, tomllib; d = tomllib.loads(pathlib.Path('/workspace/pyproject.toml').read_text()); pkgs = list(d['project'].get('dependencies', [])) + list(d['project'].get('optional-dependencies', {}).get('dev', [])); print('\n'.join(pkgs))")"
    mapfile -t PKG_ARRAY <<< "$DEPS"
    "$VENV/bin/pip" install --quiet "${PKG_ARRAY[@]}"
    echo "$HASH" > "$STAMP"
fi

echo "==> [1/3] Compiling Python modules & tests (fast mode)..."
"$VENV/bin/python" -m compileall -q modular_monolith tests

echo "==> [2/3] Running ruff linter (zero-warning gate)..."
"$VENV/bin/ruff" check modular_monolith tests

echo "==> [3/3] Running AST Architecture, SQL Schema & Unit Tests (fast mode)..."
PYTHONPATH=/workspace "$VENV/bin/python" -B -m unittest discover -s tests -v
'@
            $FastContainerScript = $FastContainerScript -replace "`r`n", "`n"

            $FastDockerArgs = @(
                "run", "--rm",
                "-v", "${ScriptDir}:/workspace",
                "-v", "modular-monolith-python-venv:/opt/modular-monolith-venv",
                "-v", "modular-monolith-python-pip-cache:/root/.cache/pip",
                "-w", "/workspace",
                "-e", "PYTHONDONTWRITEBYTECODE=1",
                "-e", "PYTHONUNBUFFERED=1",
                "-e", "PIP_DISABLE_PIP_VERSION_CHECK=1",
                "python:3.15-slim",
                "bash", "-c", $FastContainerScript
            )

            & docker @FastDockerArgs
            if ($LASTEXITCODE -ne 0) { throw "Containerized Python fast verification failed." }
        }

        Write-Host "Python runtime fast verification PASSED."
        return
    }

    # Full mode: check whether local Python has all runtime + test dependencies installed
    $HasLocalDeps = $false
    if ($PythonBin) {
        & $PythonBin -c "import argon2, fastapi, jwt, psycopg, coverage, httpx" *> $null
        if ($LASTEXITCODE -eq 0) {
            $HasLocalDeps = $true
        }
    }

    $RunId = [guid]::NewGuid().ToString("N").Substring(0, 8)
    # The RabbitMQ transport tests run against an ephemeral broker unless APP_TEST_RABBITMQ_URL is set.
    $RabbitImage = "rabbitmq:4.2-alpine"

    if ($HasLocalDeps) {
        Write-Host "==> Local Python environment has fastapi, psycopg, coverage, and httpx; running locally..."

        if (-not $env:APP_TEST_RABBITMQ_URL) {
            if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
                throw "Docker is required to start ephemeral RabbitMQ when APP_TEST_RABBITMQ_URL is not set."
            }
            $RabbitContainer = "modular-monolith-py-verify-rmq-$RunId"
            Write-Host "==> Starting ephemeral $RabbitImage container '$RabbitContainer'..."
            & docker run -d --name $RabbitContainer -p "127.0.0.1::5672" $RabbitImage | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "Failed to start ephemeral RabbitMQ container." }
        }

        if (-not $env:APP_TEST_DATABASE_URL) {
            if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
                throw "Docker is required to start ephemeral PostgreSQL 18 when APP_TEST_DATABASE_URL is not set."
            }
            $PgContainer = "modular-monolith-py-verify-pg-$RunId"
            Write-Host "==> Starting ephemeral postgres:18-alpine container '$PgContainer'..."
            & docker run -d --name $PgContainer `
                -p "127.0.0.1::5432" `
                -e "POSTGRES_USER=modular_monolith" `
                -e "POSTGRES_PASSWORD=modular_monolith_test_password" `
                -e "POSTGRES_DB=modular_monolith_test" `
                postgres:18-alpine | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "Failed to start ephemeral PostgreSQL container." }

            Wait-PostgresReady -ContainerName $PgContainer
            $PortMapping = (& docker port $PgContainer 5432/tcp | Select-Object -First 1).Trim()
            $HostPort = ($PortMapping -split ":")[-1]
            $env:APP_TEST_DATABASE_URL = "postgresql://modular_monolith:modular_monolith_test_password@127.0.0.1:${HostPort}/modular_monolith_test"
            $OwnedDbUrl = $true
        }
        if ($RabbitContainer) {
            Wait-RabbitMQReady -ContainerName $RabbitContainer
            $PortMapping = (& docker port $RabbitContainer 5672/tcp | Select-Object -First 1).Trim()
            $env:APP_TEST_RABBITMQ_URL = "amqp://guest:guest@127.0.0.1:$(($PortMapping -split ":")[-1])/"
            $OwnedRabbitUrl = $true
        }

        Write-Host "==> [1/4] Compiling Python modules & tests..."
        & $PythonBin -m compileall -q modular_monolith tests
        if ($LASTEXITCODE -ne 0) { throw "Bytecode compilation failed." }

        Write-Host "==> [2/4] Running ruff linter (zero-warning gate)..."
        if ($RuffBin) {
            & $RuffBin check modular_monolith tests
        } else {
            & $PythonBin -m ruff check modular_monolith tests
        }
        if ($LASTEXITCODE -ne 0) { throw "Ruff lint check failed." }

        Write-Host "==> [3/4] Running Architecture, Unit, PostgreSQL & RabbitMQ Integration Tests with coverage..."
        & $PythonBin -B -m coverage run -m unittest discover -s tests -v
        if ($LASTEXITCODE -ne 0) { throw "Tests failed." }

        Write-Host "==> [4/4] Enforcing the coverage gate (fail_under in pyproject.toml)..."
        & $PythonBin -m coverage report
        if ($LASTEXITCODE -ne 0) { throw "Coverage gate failed." }
    } else {
        if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
            throw "Local Python lacks runtime/test dependencies and Docker is not available."
        }

        Write-Host "==> Local Python lacks full dependencies; running verification inside python:3.15-slim container..."

        # A database or broker on this machine is reached as host.docker.internal; the ephemeral ones share a network.
        $DockerNetArgs = @("--add-host=host.docker.internal:host-gateway")
        $ContainerDbUrl = $env:APP_TEST_DATABASE_URL -replace "127\.0\.0\.1|localhost", "host.docker.internal"
        $ContainerRabbitUrl = $env:APP_TEST_RABBITMQ_URL -replace "127\.0\.0\.1|localhost", "host.docker.internal"
        if (-not $ContainerDbUrl -or -not $ContainerRabbitUrl) {
            $DockerNetwork = "modular-monolith-py-verify-net-$RunId"
            & docker network create $DockerNetwork | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "Failed to create ephemeral Docker network." }
            $DockerNetArgs += @("--network", $DockerNetwork)
        }
        if (-not $ContainerRabbitUrl) {
            $RabbitContainer = "modular-monolith-py-verify-rmq-$RunId"
            Write-Host "==> Starting ephemeral $RabbitImage '$RabbitContainer'..."
            & docker run -d --name $RabbitContainer --network $DockerNetwork $RabbitImage | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "Failed to start ephemeral RabbitMQ container." }
            $ContainerRabbitUrl = "amqp://guest:guest@${RabbitContainer}:5672/"
        }
        if (-not $ContainerDbUrl) {
            $PgContainer = "modular-monolith-py-verify-pg-$RunId"
            Write-Host "==> Starting ephemeral postgres:18-alpine '$PgContainer'..."
            & docker run -d --name $PgContainer `
                --network $DockerNetwork `
                -e "POSTGRES_USER=modular_monolith" `
                -e "POSTGRES_PASSWORD=modular_monolith_test_password" `
                -e "POSTGRES_DB=modular_monolith_test" `
                postgres:18-alpine | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "Failed to start ephemeral PostgreSQL container." }

            Wait-PostgresReady -ContainerName $PgContainer
            $ContainerDbUrl = "postgresql://modular_monolith:modular_monolith_test_password@${PgContainer}:5432/modular_monolith_test"
        }
        if ($RabbitContainer) {
            Wait-RabbitMQReady -ContainerName $RabbitContainer
        }

        $ContainerScript = @'
set -euo pipefail
VENV="/opt/modular-monolith-venv"
STAMP="$VENV/.pyproject.sha256"
HASH="$(python -V 2>&1)-$(sha256sum /workspace/pyproject.toml | awk '{print $1}')"

if [ ! -x "$VENV/bin/python" ] || [ ! -f "$STAMP" ] || [ "$(cat "$STAMP")" != "$HASH" ] || ! "$VENV/bin/python" -m pip --version >/dev/null 2>&1 || ! "$VENV/bin/python" -c "import argon2, fastapi, jwt, psycopg, coverage, httpx" 2>/dev/null || [ ! -x "$VENV/bin/ruff" ]; then
    echo "==> Provisioning cached Python 3.15 test environment in volume modular-monolith-python-venv..."
    if ! "$VENV/bin/python" -m pip --version >/dev/null 2>&1; then
        find "$VENV" -mindepth 1 -delete
        python -m venv "$VENV"
    fi
    DEPS="$(python -c "import pathlib, tomllib; d = tomllib.loads(pathlib.Path('/workspace/pyproject.toml').read_text()); pkgs = list(d['project'].get('dependencies', [])) + list(d['project'].get('optional-dependencies', {}).get('dev', [])); print('\n'.join(pkgs))")"
    mapfile -t PKG_ARRAY <<< "$DEPS"
    "$VENV/bin/pip" install --quiet "${PKG_ARRAY[@]}"
    echo "$HASH" > "$STAMP"
fi

echo "==> [1/4] Compiling Python modules & tests..."
"$VENV/bin/python" -m compileall -q modular_monolith tests

echo "==> [2/4] Running ruff linter (zero-warning gate)..."
"$VENV/bin/ruff" check modular_monolith tests

echo "==> [3/4] Running Architecture, Unit, PostgreSQL & RabbitMQ Integration Tests with coverage..."
PYTHONPATH=/workspace "$VENV/bin/coverage" run --data-file=/tmp/.coverage -m unittest discover -s tests -v

echo "==> [4/4] Enforcing the coverage gate (fail_under in pyproject.toml)..."
"$VENV/bin/coverage" report --data-file=/tmp/.coverage
'@
        $ContainerScript = $ContainerScript -replace "`r`n", "`n"

        $DockerArgs = @(
            "run", "--rm"
        ) + $DockerNetArgs + @(
            "-v", "${ScriptDir}:/workspace",
            "-v", "modular-monolith-python-venv:/opt/modular-monolith-venv",
            "-v", "modular-monolith-python-pip-cache:/root/.cache/pip",
            "-w", "/workspace",
            "-e", "PYTHONDONTWRITEBYTECODE=1",
            "-e", "PYTHONUNBUFFERED=1",
            "-e", "PIP_DISABLE_PIP_VERSION_CHECK=1",
            "-e", "APP_TEST_DATABASE_URL=$ContainerDbUrl",
            "-e", "APP_TEST_RABBITMQ_URL=$ContainerRabbitUrl",
            "python:3.15-slim",
            "bash", "-c", $ContainerScript
        )

        & docker @DockerArgs
        if ($LASTEXITCODE -ne 0) { throw "Containerized Python verification failed." }
    }

    Write-Host "Python runtime verification PASSED."
}
finally {
    if ($OwnedDbUrl) {
        if ($null -eq $PreviousDbUrl) {
            Remove-Item Env:APP_TEST_DATABASE_URL -ErrorAction SilentlyContinue
        } else {
            $env:APP_TEST_DATABASE_URL = $PreviousDbUrl
        }
    }
    if ($OwnedRabbitUrl) {
        Remove-Item Env:APP_TEST_RABBITMQ_URL -ErrorAction SilentlyContinue
    }
    if ($PgContainer) {
        & docker rm -f $PgContainer *> $null
    }
    if ($RabbitContainer) {
        & docker rm -f $RabbitContainer *> $null
    }
    if ($DockerNetwork) {
        & docker network rm $DockerNetwork *> $null
    }
    Remove-Item -Path (Join-Path $ScriptDir ".coverage") -Force -ErrorAction SilentlyContinue
    Get-ChildItem -Path $ScriptDir -Recurse -Directory -Filter "__pycache__" -ErrorAction SilentlyContinue |
        Remove-Item -Recurse -Force -ErrorAction SilentlyContinue
    Pop-Location
}
