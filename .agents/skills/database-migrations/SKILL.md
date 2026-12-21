---
name: database-migrations
description: Change a module's PostgreSQL schema (tables, columns, indexes, seed rows) in any runtime. The schema comes from one .NET EF Core migration per module.
---

# Change a module's schema

Each module has exactly one migration, `InitialCreate`, in `runtimes/dotnet/src/Api/Modules/<Module>/Database/Migrations/`. The schema files of the other runtimes are generated from it. This holds even when the task is only about Go or Python: start in .NET.

1. Change the entities and their `IEntityTypeConfiguration` in `runtimes/dotnet/src/Api/Modules/<Module>/`. Names become `snake_case` on their own. Set a length on strings, a precision on decimals, and store enums as strings.
2. Delete everything in the module's `Migrations/` folder, then build and generate the migration again:

   ```sh
   cd runtimes/dotnet && dotnet tool restore && dotnet build ModularMonolith.slnx && dotnet ef migrations add InitialCreate \
     --project src/Api/ModularMonolith.Api.csproj --startup-project src/Api/ModularMonolith.Api.csproj \
     --context <Module>DbContext --output-dir Modules/<Module>/Database/Migrations \
     --namespace ModularMonolith.Modules.<Module>.Database.Migrations --no-build
   ```

3. Keep it to tables, indexes, extensions and seed rows. The next step refuses anything else.
4. Back in the repository root, write the schema files of the other runtimes: `dotnet run scripts/SyncRuntimeSchemas.cs`. Commit them with the migration. A project without that script has only .NET, so skip this step.
5. Update the SQL that reads and writes the changed tables, in every runtime the task covers.
6. Recreate local databases with `docker compose down -v`. This deletes the local data. A runtime refuses to start on a schema from another migration.

A product built from this template switches to normal additive migrations once it has production data.
