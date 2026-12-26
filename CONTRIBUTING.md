# Contributing to the Modular Monolith reference app

## Prerequisites

- **.NET 11 SDK** (`11.0.100`+, pinned via [runtimes/dotnet/global.json](runtimes/dotnet/global.json))
- **Node.js 24+** and **npm**
- **Docker** (for `docker-compose.yml` and `Testcontainers.PostgreSql` integration tests)

## Workflow

0. Enable the tracked git hooks once per clone: `./scripts/install-hooks.sh` (or `./scripts/install-hooks.ps1`).
1. Read [AGENTS.md](AGENTS.md) and keep every change scoped to its owning module (`runtimes/dotnet/src/Api/Modules/<Module>/`).
2. Run the fast verification gate during inner-loop iteration:
   ```powershell
   ./scripts/verify.ps1 -Fast -SkipWeb
   # or: ./scripts/verify.sh --fast --skip-web
   ```
3. Before opening a pull request, run the full quality gate:
   ```powershell
   ./scripts/verify.ps1
   # or: ./scripts/verify.sh
   ```
4. Ensure:
   - `dotnet build runtimes/dotnet/ModularMonolith.slnx` finishes with **0 warnings and 0 errors**.
   - `ModularMonolith.ArchitectureTests` confirms strict module boundaries, acyclic project references, `snake_case` schema ownership, and zero `public` or cross-schema SQL queries.
   - Contended domain invariants include a PostgreSQL integration test in `ModularMonolith.IntegrationTests`.
