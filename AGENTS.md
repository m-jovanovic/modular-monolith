# Modular Monolith

One application, implemented six times. `runtimes/{dotnet,rust,go,typescript,python,java}` serve the same HTTP API from the same PostgreSQL schemas and publish the same events. .NET is the reference. The root holds what the six share: `tests/` (black-box conformance suite), `web/`, `cli/`, `infra/`, `scripts/` and `docs/`.

A behaviour change belongs in all six runtimes unless the task names some of them. If you change only some, say which ones are now behind. When the API or the events change, update the conformance suite and `docs/runtime-conformance-spec.md` too. The suite checks exact fields, so name the runtimes that have the change.

## Commands

`verify.ps1` takes the same options in PowerShell form (`-Runtime go -Fast -SkipWeb`).

```sh
./scripts/verify.sh --runtime go --fast --skip-web   # build, lint, architecture and SQL rules, unit tests; any runtime, or all
./scripts/verify.sh --runtime go                     # adds integration tests and coverage (Docker)
./scripts/verify.sh --runtime all --conformance      # the same black-box suite against every runtime (Docker)
APP_RUNTIME=go docker compose up -d --build          # the whole stack; copy .env.example to .env first
```

- While you change Rust code, set `CARGO_PROFILE=dev` for `docker compose up --build`: a rebuild takes seconds instead of minutes, but the API runs slower.
- The scripts need the .NET 11 SDK for every runtime: the SQL audit and the schema generator are C#.
- To run the integration tests of the other runtimes without Docker, set `APP_TEST_DATABASE_URL` to an empty PostgreSQL 18 database, with a user that may create databases, and `APP_TEST_RABBITMQ_URL` to a broker.

## Compute

Builds here use every core, and several agents often share one machine.

- **Verify what you changed**: `--fast --runtime <name>` while you work, and the full gate for that runtime once before you push. Use `--runtime all` only for a change that touches every runtime.
- **One heavy job at a time on a machine**: a Rust build, a conformance run, a full gate or a benchmark. On a shared machine, check `docker ps` before you start one, and never start anything during a benchmark.
- **.NET edit loop**: add `-p:RunAnalyzers=false` to `dotnet build`. The analyzers are over half of the build's CPU, and `verify.sh` runs them.
- **Conformance**: set `APP_SKIP_IMAGE_BUILD=true` to reuse the runtime's image when only the tests changed.
- **Local stack**: add `--scale otel-lgtm=0` to `docker compose up` when you don't need traces. Grafana holds about 475 MB while idle.
- **Waiting for checks**: a cloud session is told when a pull request's checks finish. End the turn instead of polling with `sleep`, which spends the usage limit on nothing.
- **No .NET SDK in a cloud session**: copy it from the image instead of leaving the first check to CI: `docker cp "$(docker create mcr.microsoft.com/dotnet/sdk:11.0)":/usr/share/dotnet ~/dotnet`, then put `~/dotnet` on `PATH` and in `DOTNET_ROOT`. Start `dockerd` first if it isn't running.

## Rules

Architecture tests in every runtime enforce these, and their failure messages name the fix. Never weaken a test to get a change through.

- A module uses another module only through its `contracts`. The host uses only a module's root and `contracts`.
- A module's SQL names its own schema on every table (`orders.orders`) and never touches another module's schema or `public`.
- `modular-monolith.json` lists every module, its schema and the modules whose `contracts` it may use (`dependsOn`). Update it in the same change as a new module or dependency. `node cli/create-modular-monolith/bin/create-modular-monolith.mjs check` tests it on all six runtimes in seconds.

Tests can't fully check these:

- **Data from another module**: keep a local copy, updated by that module's events. Call another module's public API in `contracts` only when a request must validate or snapshot something right now, and never to change its state. For a report that needs facts from several modules, follow `docs/cross-module-reports.md`.
- **Event handlers**: events arrive more than once, at the same time, and out of order. Lock the aggregate's row, check its state, and give the right result when a later event comes first. `ReserveOrderStock` and `CreateShipmentForOrder` show how.
- **Publishing**: raise a domain event on the aggregate. It is written to the module's outbox in the same transaction as the change. Don't publish to the bus from a command handler.
- **Locking**: load what you change with `SELECT ... FOR UPDATE`. Lock several rows in one sorted statement (`ORDER BY product_id FOR UPDATE`), or concurrent orders deadlock.
- **Errors**: return a `Result` for an expected failure (it becomes RFC 9457 `ProblemDetails`). Exceptions are for infrastructure faults.
- **Simplicity**: one file per use case, concrete classes, no interface with a single implementation. `contracts` is the exception.

## Schema changes

The schema comes from the .NET entities, **also when you work in another runtime**. Each module has one EF Core migration, and the `schema.sql` and `schema-sql.ts` files of the other five runtimes are generated from it. Don't edit any of these by hand.

1. Change the entities or their `IEntityTypeConfiguration` in `runtimes/dotnet/src/Api/Modules/<Module>/`.
2. Run `dotnet run scripts/SyncRuntimeSchemas.cs -- --regenerate <Module>`. It replaces the module's migration and writes the other five files.
3. Update the SQL in each runtime. A new column must be nullable or have a default until every runtime writes it.
4. Recreate the local database with `docker compose down -v`, which deletes its data. A runtime refuses to start on an older schema.

## Skills

`.agents/skills/` has a playbook for each multi-step job: `scaffold-module`, `domain-adaptation` and `observe-telemetry`. For anything else, copy the nearest existing use case.

## Git workflow

- **Worktrees**: on a local machine, work in `.worktrees/<task>`, never in the primary checkout: `git worktree add -b feat/<task> .worktrees/<task> origin/main`. Remove the worktree and its branch after the merge. Cloud sessions are already isolated.
- **Commit authorship and zero AI attribution**: commit as `Milan Jovanović <milannis.995@gmail.com>`, with no AI co-author, session link or "Generated with" line in commits or pull requests.
- Run `./scripts/install-hooks.sh` once per clone. Open a pull request to `main` and fix its checks until they pass.
