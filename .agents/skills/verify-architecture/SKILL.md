---
name: verify-architecture
description: >-
  Executes the Orbit Software Factory verification gates (zero-warning Roslyn + SonarAnalyzer
  build, 49+ Architecture & Schema-per-Module guardrails, Unit tests, Testcontainers PostgreSQL
  integration tests, and Web UI build) and diagnoses boundary or schema violations. Use this
  skill before completing any code change or when troubleshooting test/build failures.
---

# Verify Architecture & Quality Gates

## 1. Fast Inner-Loop Gate (~5 seconds on .NET; supports all 6 runtimes)

```powershell
# PowerShell (.NET 11 default, or -Runtime <dotnet|rust|go|typescript|python|java|all>)
./scripts/verify.ps1 -Fast -SkipWeb
./scripts/verify.ps1 -Runtime all -Fast -SkipWeb

# Bash
./scripts/verify.sh --fast --skip-web
./scripts/verify.sh --runtime all --fast --skip-web
```

Runs:
1. Zero-warning compiler/linter gate (`dotnet build` + `SonarAnalyzer.CSharp`, `cargo clippy -D warnings`, `go vet`, `tsc --strict`, `ruff`, `javac -Werror`)
2. Module isolation, layer purity, acyclic graph, and SQL `<schema>.<table>` guardrails (`Orbit.ArchitectureTests` + `PolyglotCli.cs -- audit-sql` + native AST/ArchUnit tests)
3. Domain invariant, `PBKDF2-HMAC-SHA512`, and Bounded-Channel Pub/Sub unit tests

## 2. Full Pre-Completion & Black-Box Conformance Gate (Requires Docker)

```powershell
./scripts/verify.ps1
./scripts/verify.ps1 -Runtime all -Conformance
# or: ./scripts/verify.sh --runtime all --conformance
```

Additionally runs:
4. `Orbit.IntegrationTests` (Disposable PostgreSQL 17 via `Testcontainers.PostgreSql`: schema isolation, `/health` & `/ready`, end-to-end Outbox -> Channels EventBus -> Inbox sagas, shortage compensation, and concurrent HTTP race proof)
5. `npm run build` in `src/Web` (`tsc -b && vite build`)

## 3. Diagnosing Common Guardrail Failures

| Failing Test | Root Cause & Correct Fix |
| :--- | :--- |
| `Module_ShouldNotDependOn_AnyOtherModulesInternalLayers` | A module referenced another module's `Domain`, `Application`, `Presentation`, or `Infrastructure`. Move shared DTOs/events into `<Producer>.IntegrationEvents` or `<Producer>.PublicApi`. |
| `DomainEntities_ShouldBeSealed_AndHavePrivateParameterlessConstructor` | An `Entity` subclass is missing `sealed` or `private MyEntity() { }`. Add both in `*.Domain`. |
| `ApplicationHandlersAndValidators_ShouldBeInternalAndSealed` | A `*CommandHandler` or `*QueryHandler` was declared `public` or non-sealed, or its class name does not end with `CommandHandler` / `QueryHandler`. |
| `EveryModuleDbContext_MustMapAllEntitiesAndOutboxInboxToItsOwnedSchemaInSnakeCase` | `modelBuilder.HasDefaultSchema(Schemas.<Module>)` or Outbox/Inbox `ApplyConfiguration` is missing on `<Module>DbContext`, or a table name contains uppercase characters. |
| `ModuleSqlQueries_MustExplicitlyTargetOnlyOwnedSchema...` | A Dapper query omitted `<schema>.` (`FROM products` instead of `FROM catalog.products`) or queried a foreign schema. Rewrite using an integration-event local projection or `PublicApi`. |
| `EventBus recorded unexpected dead-letter(s)` | An `IntegrationEventHandler` threw during async processing. Read the exception message included in the failure output and fix the consumer command/query. |
