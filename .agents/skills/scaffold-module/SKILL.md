---
name: scaffold-module
description: >-
  Scaffolds a new Bounded Context module end-to-end as a folder under src/Api/Modules in the Orbit.Api project
  (Contracts, Domain, Features, Database), isolated PostgreSQL schema, Outbox/Inbox tables,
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
   - The script creates `src/Api/Modules/<ModuleName>/` with `Contracts/`, `Domain/`, `Features/`, `Database/<ModuleName>DbContext.cs`, `Database/Schemas.cs`, `Permissions.cs`, `Tags.cs`, and `<ModuleName>Module.cs`. No new project is needed: `src/Api/Orbit.Api.csproj` compiles every module folder.
   - If other modules need synchronous read-only lookups into `<ModuleName>`, add an `I<ModuleName>PublicApi` interface and snapshot records in `Contracts/` and implement them in `Features/`.

2. **Register in `Orbit.Api`**:
   - Call `builder.Services.Add<ModuleName>Module(builder.Configuration);` and `app.Map<ModuleName>Endpoints();` in `src/Api/Program.cs`.
   - Add `await MigrateContextAsync<<ModuleName>DbContext>(scope.ServiceProvider, logger);` in `src/Api/Extensions/SystemAndMigrationExtensions.cs`.

3. **Add Use Cases**: follow `../add-vertical-slice/SKILL.md` for each feature (one file per use case in `Features/<Area>/`).

4. **Register Permissions (If Needed)**:
   - Add module permission constants (`<schema>:read`, `<schema>:modify`) to `Orbit.Modules.Users.Domain.Users.Permission` and `RoleConfiguration` in `src/Api/Modules/Users/Database/`, then add a `UsersDbContext` migration.

5. **Generate Initial EF Core Migration**:
   - Build the solution first: `dotnet build Orbit.slnx`
   - Generate the schema-scoped migration:
     `dotnet ef migrations add InitialCreate --project src/Api/Orbit.Api.csproj --startup-project src/Api/Orbit.Api.csproj --context <ModuleName>DbContext --output-dir <ModuleName>/Database/Migrations --namespace Orbit.Modules.<ModuleName>.Database.Migrations --no-build`

6. **Register in Guardrail Tests (Mandatory)**:
   - Add `<ModuleName>` to `ModuleDescriptorCatalog.All` in `tests/Orbit.ArchitectureTests/ArchitectureAndBoundaryTests.cs`.
   - Add `<ModuleName>DbContext` to `SchemaPerModuleTests.EveryModuleDbContext_MustMapAllEntitiesAndOutboxInboxToItsOwnedSchemaInSnakeCase` in `tests/Orbit.ArchitectureTests/SchemaPerModuleTests.cs`.
   - Add `<schema_name>` to `WaitForAsyncProcessingAsync` and `requiredSchemas` in `tests/Orbit.IntegrationTests/PostgresSchemaAndSagaIntegrationTests.cs`.
   - Update the Module Ownership table in root `AGENTS.md`.

## Validation

Run `./scripts/verify.ps1 -Fast -SkipWeb` (or `./scripts/verify.sh --fast --skip-web`) and verify every parameterized test in `Orbit.ArchitectureTests` executes and passes for `<ModuleName>`.
