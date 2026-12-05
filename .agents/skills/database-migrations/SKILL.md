---
name: database-migrations
description: >-
  Manages PostgreSQL schema-per-module persistence, EF Core entity configurations, snake_case
  naming, xmin concurrency tokens, FOR UPDATE row locks, and per-module EF Core migrations.
  Use this skill whenever adding or modifying database entities, columns, indexes, migrations,
  or Dapper SQL queries.
---

# PostgreSQL Schema-per-Module & Migrations

> **Polyglot Note**: Every runtime (`dotnet`, `rust`, `go`, `typescript`, `python`, `java`) shares the **exact same 5 PostgreSQL 18 schemas, `snake_case` tables, Outbox/Inbox DDL, and `SELECT *, xmin ... ORDER BY product_id FOR UPDATE` locking rules** (see [polyglot-adapters.md](../polyglot-adapters.md) and `docs/runtime-conformance-spec.md`).

## Mandatory Schema Rules

1. **Exclusive Schema Ownership**:
   - Every `<Module>DbContext` MUST call `modelBuilder.HasDefaultSchema(Schemas.<Module>);` and apply `OutboxMessageConfiguration`, `OutboxMessageConsumerConfiguration`, `InboxMessageConfiguration`, and `InboxMessageConsumerConfiguration`.
   - `AddModuleDatabase` automatically configures `__EFMigrationsHistory` inside `<module_schema>` and enables `.UseSnakeCaseNamingConvention()`.
   - **Zero tables are allowed in `public`** (verified statically by `SchemaPerModuleTests` and at runtime by `VerifyZeroPublicSchemaTablesAsync`).

2. **EF Core Mapping & Concurrency Conventions**:
   - Configure explicit lowercase `snake_case` table names (`builder.ToTable("stock_items")`), string max lengths, `decimal` `HasPrecision(18, 2)`, and enum `.HasConversion<string>().HasMaxLength(30)`.
   - Backing-field collections (`private readonly List<OrderItem> _items = [];`) require `builder.Navigation(o => o.Items).UsePropertyAccessMode(PropertyAccessMode.Field);`.
   - Add PostgreSQL `xmin` optimistic concurrency on contended aggregates: `builder.Property<uint>("xmin").IsRowVersion();`.
   - **Critical PostgreSQL `FromSql` + `xmin` Rule**: Whenever locking rows with `FromSql` on an entity configured with `xmin`, include `xmin` explicitly in the `SELECT` projection:
     `SELECT *, xmin FROM inventory.stock_items WHERE product_id = ANY({orderedIds}) ORDER BY product_id FOR UPDATE`
     (PostgreSQL omits system column `xmin` from `SELECT *`).

3. **Dapper Read SQL Rules**:
   - Every `FROM`, `JOIN`, `INTO`, or `UPDATE` clause inside a module MUST explicitly prefix the owning schema (`FROM orders.orders o`).
   - Never query or join another module's schema.

## Generating a Module Migration

1. Build the solution first (`dotnet build ModularMonolith.slnx`).
2. Run `dotnet ef migrations add` against the `ModularMonolith.Api` project (which holds the modules), selecting the module's `DbContext` and migrations folder:
   ```sh
   dotnet ef migrations add <MigrationName> \
     --project src/Api/ModularMonolith.Api.csproj \
     --startup-project src/Api/ModularMonolith.Api.csproj \
     --context <Module>DbContext \
     --output-dir <Module>/Database/Migrations \
     --namespace ModularMonolith.Modules.<Module>.Database.Migrations \
     --no-build
   ```
3. Inspect the generated migration in `src/Api/Modules/<Module>/Database/Migrations/` to confirm `schema: "<module_schema>"` is present on every `CreateTable` / `AddColumn` operation.

## Validation

Run `dotnet test tests/ModularMonolith.ArchitectureTests/ModularMonolith.ArchitectureTests.csproj` and `dotnet test tests/ModularMonolith.IntegrationTests/ModularMonolith.IntegrationTests.csproj`.
