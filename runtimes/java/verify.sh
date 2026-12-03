#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "==> Orbit Java 21 Runtime Verification (javac -Xlint:all -Werror + ArchUnit + JUnit 5)"

if command -v mvn >/dev/null 2>&1; then
    (cd "$SCRIPT_DIR" && mvn -B test)
else
    echo "Local 'mvn' not found; executing inside Docker (maven:3.9-eclipse-temurin-21) with orbit-m2-cache..."
    docker run --rm \
        -v "${SCRIPT_DIR}:/workspace" \
        -v "orbit-m2-cache:/root/.m2" \
        -w /workspace \
        maven:3.9-eclipse-temurin-21 \
        mvn -B test
fi

echo "==> Orbit Java 21 verification passed with zero warnings!"
