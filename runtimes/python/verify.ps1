$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Push-Location $ScriptDir

try {
    $env:PYTHONDONTWRITEBYTECODE = "1"

    Write-Host "==> [1/3] Compiling Orbit Python modules & tests..."
    python -m compileall -q orbit tests
    if ($LASTEXITCODE -ne 0) { throw "Bytecode compilation failed." }

    if (Get-Command ruff -ErrorAction SilentlyContinue) {
        Write-Host "==> [2/3] Running ruff linter (zero-warning gate)..."
        ruff check orbit tests
        if ($LASTEXITCODE -ne 0) { throw "Ruff lint check failed." }
    } elseif (Test-Path ".venv/Scripts/ruff.exe") {
        Write-Host "==> [2/3] Running .venv ruff linter (zero-warning gate)..."
        & ".venv/Scripts/ruff.exe" check orbit tests
        if ($LASTEXITCODE -ne 0) { throw "Ruff lint check failed." }
    } else {
        Write-Host "==> [2/3] ruff not in host PATH (enforced inside Dockerfile verify stage)."
    }

    Write-Host "==> [3/3] Running AST Architecture, SQL Schema & Unit Tests..."
    python -B -m unittest discover -s tests -v
    if ($LASTEXITCODE -ne 0) { throw "Unit or Architecture tests failed." }

    Write-Host "Orbit Python runtime verification PASSED."
}
finally {
    Get-ChildItem -Path $ScriptDir -Recurse -Directory -Filter "__pycache__" -ErrorAction SilentlyContinue |
        Remove-Item -Recurse -Force -ErrorAction SilentlyContinue
    Pop-Location
}
