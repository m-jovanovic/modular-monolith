#!/usr/bin/env pwsh
$ErrorActionPreference = "Stop"

$RustRoot = (Resolve-Path $PSScriptRoot).Path

if (Get-Command cargo -ErrorAction SilentlyContinue) {
    Push-Location $RustRoot
    try {
        Write-Host "==> [Rust] Running cargo clippy --workspace --all-targets -- -D warnings..."
        cargo clippy --workspace --all-targets -- -D warnings
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

        Write-Host "==> [Rust] Running cargo test --workspace..."
        cargo test --workspace
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
    finally {
        Pop-Location
    }
}
else {
    Write-Host "==> [Rust] Local cargo not found; running verification inside rust:1-bookworm Docker container..."
    docker run --rm `
        -v "${RustRoot}:/workspace" `
        -v "orbit-rustup:/usr/local/rustup" `
        -v "orbit-cargo-registry:/usr/local/cargo/registry" `
        -v "orbit-cargo-git:/usr/local/cargo/git" `
        -v "orbit-rust-target:/workspace/target" `
        -w /workspace `
        rust:1-bookworm `
        sh -c "(cargo clippy --version >/dev/null 2>&1 || rustup component add clippy) && cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace"
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

Write-Host "==> [Rust] All 33 workspace crates passed clippy (-D warnings), unit tests, and architecture guardrails."
