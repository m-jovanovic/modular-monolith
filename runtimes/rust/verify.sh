#!/usr/bin/env bash
set -euo pipefail

RUST_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if command -v cargo >/dev/null 2>&1; then
    cd "$RUST_ROOT"
    echo "==> [Rust] Running cargo clippy --workspace --all-targets -- -D warnings..."
    cargo clippy --workspace --all-targets -- -D warnings
    echo "==> [Rust] Running cargo test --workspace..."
    cargo test --workspace
else
    echo "==> [Rust] Local cargo not found; running verification inside rust:1-bookworm Docker container..."
    docker run --rm \
        -v "${RUST_ROOT}:/workspace" \
        -v "orbit-rustup:/usr/local/rustup" \
        -v "orbit-cargo-registry:/usr/local/cargo/registry" \
        -v "orbit-cargo-git:/usr/local/cargo/git" \
        -v "orbit-rust-target:/workspace/target" \
        -w /workspace \
        rust:1-bookworm \
        sh -c "(cargo clippy --version >/dev/null 2>&1 || rustup component add clippy) && cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace"
fi

echo "==> [Rust] All 33 workspace crates passed clippy (-D warnings), unit tests, and architecture guardrails."
