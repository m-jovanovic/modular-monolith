# Testing & Verification Rules (`tests/`)

## Test Suites

1. **`Orbit.ArchitectureTests`** (Sub-second, zero Docker required):
   - `ModuleIsolationTests`: Verifies every type in `Orbit.Modules` belongs to a module namespace, modules only use each other through `Orbit.Modules.<Module>.Contracts`, `Contracts` stay free of module internals and frameworks, and the `.csproj` graph is acyclic with `Orbit.Api` as the only composition root.
   - `LayerDependencyTests`: Verifies `Domain` purity (no `Features`, `Database`, `Contracts`, EF Core, Dapper, Npgsql, FluentValidation, or ASP.NET Core) and that `Database` never depends on `Features` or HTTP.
   - `CodingConventionsAndDddTests`: Enforces `sealed` entities with `private` parameterless constructors, `*DomainEvent` in `Domain` / `*IntegrationEvent` in `Contracts`, `internal sealed` handlers and validators, and `internal static` `*Endpoint` classes in `Features`.
   - `SchemaPerModuleTests`: Inspects every `DbContext` model offline to prove 100% of entities (including Outbox/Inbox/join tables) map to the module's owned `snake_case` schema (never `public`), and scans all SQL string literals for cross-schema or unqualified table references.
2. **`Orbit.UnitTests`**:
   - Fast tests for domain aggregate state machines and `Orbit.Common.EventBus` (`ChannelEventBusPubSubTests` verifying topic-only routing, subscriber failure isolation, retry backoff, and dead-letter replay).
3. **`Orbit.IntegrationTests`**:
   - Real PostgreSQL 17 integration tests via `Testcontainers.PostgreSql` and `WebApplicationFactory<Program>`.
   - Synchronize async Outbox -> Channels EventBus -> Inbox flows with `await factory.WaitForAsyncProcessingAsync()` — never use arbitrary `Task.Delay` sleeps.
   - Contended domain invariants (e.g., last-unit stock reservation) require concurrent HTTP race tests proving database lock correctness.

## Guardrail Policy

- **Never** weaken, skip, or delete an architecture or schema test to force a build green. Fix the violating dependency or schema mapping in `src/`.
- Whenever a new module is added, register it in `ModuleDescriptorCatalog.All` and `SchemaPerModuleTests` so all parameterized theories cover it automatically.
