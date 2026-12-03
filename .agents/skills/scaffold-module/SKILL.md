---
name: scaffold-module
description: >-
  Scaffolds a new Bounded Context module end-to-end with Domain, IntegrationEvents, Application,
  Presentation, and Infrastructure projects, isolated PostgreSQL schema, Outbox/Inbox tables,
  API host registration, Dockerfile layer entries, EF Core migration, and ArchitectureTests coverage.
  Use this skill whenever adding a new module to the solution.
---

# Scaffold a New Module End-to-End

## Steps

> **Polyglot Note**: When targeting `rust`, `go`, `typescript`, `python`, or `java` under `runtimes/*`, pass `-Runtime <lang>` (PowerShell) or `--runtime <lang>` (Bash) and consult [polyglot-adapters.md](../polyglot-adapters.md).

1. **Run the Module Scaffolder Script**:
   - Windows / PowerShell:
     `pwsh ./scripts/new-module.ps1 -ModuleName <ModuleName> -SchemaName <schema_name> [-Runtime <dotnet|rust|go|typescript|python|java>]`
   - Linux / macOS / Bash:
     `./scripts/new-module.sh <ModuleName> <schema_name> [--runtime <dotnet|rust|go|typescript|python|java>]`
   - Optional: If other modules require synchronous read-only lookups into `<ModuleName>`, also create `src/Modules/<ModuleName>/Orbit.Modules.<ModuleName>.PublicApi` (zero internal module references).

2. **Add Projects to `Orbit.slnx`**:
   - Add `<Folder Name="/Modules/<ModuleName>/">` in [Orbit.slnx](../../../Orbit.slnx) listing `.Domain`, `.IntegrationEvents` (and `.PublicApi` if created), `.Application`, `.Presentation`, and `.Infrastructure`.

3. **Register in `Orbit.Api` & `src/Api/Dockerfile`**:
   - Add a `ProjectReference` from `src/Api/Orbit.Api.csproj` ONLY to `Orbit.Modules.<ModuleName>.Infrastructure.csproj`.
   - Call `builder.Services.Add<ModuleName>Module(builder.Configuration);` in `src/Api/Program.cs`.
   - Add `await MigrateContextAsync<<ModuleName>DbContext>(scope.ServiceProvider, logger);` in `src/Api/Extensions/SystemAndMigrationExtensions.cs`.
   - Add `COPY` lines for the new module's `.csproj` files in `src/Api/Dockerfile` (before `RUN dotnet restore`) so Docker layer caching stays valid.

4. **Register Permissions (If Needed)**:
   - Add module permission constants (`<schema>:read`, `<schema>:modify`) to `Orbit.Modules.Users.Domain.Users.Permission` and `RoleConfiguration` in `Orbit.Modules.Users.Infrastructure`, then add a `UsersDbContext` migration.

5. **Generate Initial EF Core Migration**:
   - Build the solution first: `dotnet build Orbit.slnx`
   - Generate the schema-scoped migration:
     `dotnet ef migrations add InitialCreate --project src/Modules/<ModuleName>/Orbit.Modules.<ModuleName>.Infrastructure --startup-project src/Api/Orbit.Api.csproj --context <ModuleName>DbContext --output-dir Database/Migrations --no-build`

6. **Register in Guardrail Tests (Mandatory)**:
   - Add `<ModuleName>` to `ModuleDescriptorCatalog.All` in `tests/Orbit.ArchitectureTests/ArchitectureAndBoundaryTests.cs`.
   - Add `<ModuleName>DbContext` to `SchemaPerModuleTests.EveryModuleDbContext_MustMapAllEntitiesAndOutboxInboxToItsOwnedSchemaInSnakeCase` in `tests/Orbit.ArchitectureTests/SchemaPerModuleTests.cs`.
   - Add `<schema_name>` to `WaitForAsyncProcessingAsync` and `requiredSchemas` in `tests/Orbit.IntegrationTests/PostgresSchemaAndSagaIntegrationTests.cs`.
   - Update the Module Ownership table in root `AGENTS.md`.

## Validation

Run `./scripts/verify.ps1 -Fast -SkipWeb` (or `./scripts/verify.sh --fast --skip-web`) and verify every parameterized test in `Orbit.ArchitectureTests` executes and passes for `<ModuleName>`.
