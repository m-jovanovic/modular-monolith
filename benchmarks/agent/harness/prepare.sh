#!/usr/bin/env bash
# Creates one benchmark workspace: a fresh git repository holding the template at a fixed commit,
# with or without the guardrails, and without this benchmark (tasks and hidden tests stay out of sight).
#
#   prepare.sh <commit> <condition: on|off> <dest-dir>
#
# "on"  = the repository exactly as published (AGENTS.md / CLAUDE.md, .agents/skills, architecture and SQL tests).
# "off" = the same code with the agent-facing instructions, the skills and every architecture/SQL guardrail test
#         removed. Docs, README, unit and integration tests, and the zero-warning build settings stay.
set -euo pipefail
COMMIT="$1"; CONDITION="$2"; DEST="$3"
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"

[ -e "$DEST" ] && { echo "refusing to overwrite $DEST" >&2; exit 1; }
mkdir -p "$DEST"
git -C "$REPO" archive --format=tar "$COMMIT" | tar -x -C "$DEST"
cd "$DEST"

# Never visible to the agent in either condition.
rm -rf benchmarks/agent .mcp.json

if [ "$CONDITION" = "off" ]; then
  # Agent-facing instructions and skills.
  find . -name AGENTS.md -delete
  rm -f CLAUDE.md
  rm -rf .agents

  # .NET: architecture + schema-per-module + SQL scanner suite.
  rm -rf tests/ModularMonolith.ArchitectureTests
  sed -i '/ModularMonolith.ArchitectureTests/d' ModularMonolith.slnx src/Api/ModularMonolith.Api.csproj
  sed -i 's#dotnet test tests/ModularMonolith.ArchitectureTests/ModularMonolith.ArchitectureTests.csproj#true#' scripts/verify.sh
  sed -i 's#dotnet test tests/ModularMonolith.ArchitectureTests/ModularMonolith.ArchitectureTests.csproj#$null#' scripts/verify.ps1
  # Go
  rm -rf runtimes/go/tests/architecture
  # Rust
  rm -rf runtimes/rust/crates/architecture-tests
  sed -i '/"crates\/architecture-tests",/d' runtimes/rust/Cargo.toml
  # TypeScript
  rm -f runtimes/typescript/tests/architecture.test.ts
  sed -i 's# tests/architecture.test.ts##g' runtimes/typescript/package.json
  # Python
  rm -f runtimes/python/tests/test_architecture.py
  # Java
  rm -rf runtimes/java/src/test/java/io/modularmonolith/architecture
elif [ "$CONDITION" != "on" ]; then
  echo "condition must be on or off" >&2; exit 1
fi

git init -q -b main
git -c user.name=bench -c user.email=bench@localhost add -A
git -c user.name=bench -c user.email=bench@localhost commit -q -m "baseline"
echo "$DEST ($CONDITION @ ${COMMIT:0:7})"
