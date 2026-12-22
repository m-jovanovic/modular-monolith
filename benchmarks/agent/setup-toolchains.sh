#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# Limit the build context to the dependency list and the Dockerfile.
tar -cf - -C "$here" Dockerfile -C "$here/../../runtimes/python" pyproject.toml |
  docker build -t "${BENCH_IMAGE:-mm-bench:local}" --build-arg "CLAUDE_VERSION=${CLAUDE_VERSION:-2.1.353}" -
docker pull postgres:18-alpine
