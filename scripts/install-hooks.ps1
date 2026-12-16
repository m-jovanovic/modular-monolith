#!/usr/bin/env pwsh
# Points git at the tracked hooks in .githooks/. Run once per clone; every worktree shares the setting.
$ErrorActionPreference = "Stop"
Push-Location (git -C $PSScriptRoot rev-parse --show-toplevel)
try {
    git config core.hooksPath .githooks
    Write-Host "Git hooks enabled from .githooks/ (commit-msg, pre-commit)."
}
finally {
    Pop-Location
}
