# Architecture & PostgreSQL Schema Ownership

## 1. Solution Structure

```text
Orbit.slnx
├── src/
│   ├── Api/                              # Composition root, OpenAPI/Scalar, Health/Readiness, Dockerfile
│   ├── Common/
│   │   ├── Orbit.Common.Domain           # Entity, IDomainEvent, Result<T>, Error, ValidationError
│   │   ├── Orbit.Common.Application      # CQRS interfaces, IEventBus abstractions, IDbConnectionFactory
│   │   ├── Orbit.Common.Presentation     # IEndpoint auto-discovery, ApiResults (RFC 9457 ProblemDetails)
│   │   ├── Orbit.Common.EventBus         # Standalone System.Threading.Channels Topic Pub/Sub broker
│   │   └── Orbit.Common.Infrastructure   # EF Outbox/Inbox, CQRS decorators, JWT/RBAC, OpenTelemetry
│   ├── Modules/
│   │   ├── Users/                        # Domain, Application, Presentation, Infrastructure, IntegrationEvents
│   │   ├── Catalog/                      # + Catalog.PublicApi (ICatalogPublicApi)
│   │   ├── Inventory/
│   │   ├── Orders/
│   │   └── Shipments/
│   └── Web/                              # React 19 + TypeScript + Vite + TailwindCSS v4 Console
└── tests/
    ├── Orbit.ArchitectureTests           # 49 static IL, ProjectReference, DDD, DbContext & SQL schema checks
    ├── Orbit.UnitTests                   # Domain state machines & Channels Topic Pub/Sub isolation tests
    └── Orbit.IntegrationTests            # Testcontainers PostgreSQL 17 sagas, readiness & race proofs
```

## 2. Dependency Direction Inside Every Module

```mermaid
flowchart LR
    Api["Orbit.Api"] --> Infra["Module.Infrastructure"]
    Infra --> Pres["Module.Presentation"]
    Infra --> App["Module.Application"]
    Infra --> Dom["Module.Domain"]
    Pres --> App
    App --> Dom
    App --> Contracts["Module.IntegrationEvents / PublicApi"]
```

- **`Domain`** has zero framework dependencies (references only `Orbit.Common.Domain`).
- **`Application`** orchestrates use cases and never references EF Core, Npgsql, or ASP.NET Core.
- **`Presentation`** defines `internal sealed` Minimal API `IEndpoint`s and never touches `Infrastructure` or Dapper/EF Core.
- **`Infrastructure`** wires persistence, repositories, Outbox/Inbox, and module DI; only `Orbit.Api` can reference it.

## 3. Four-Layer Schema-per-Module Enforcement

1. **EF Core Configuration**: Every `<Module>DbContext` calls `modelBuilder.HasDefaultSchema(Schemas.<Module>)` and places its `__EFMigrationsHistory`, `outbox_messages`, and `inbox_messages` tables inside `<module_schema>`.
2. **Offline Model Inspection (`SchemaPerModuleTests`)**: Instantiates every `DbContext` in `Orbit.ArchitectureTests` and verifies every entity and column uses lowercase `snake_case` inside the module's exclusive schema (never `public`).
3. **Static SQL Literal Scanner (`SchemaPerModuleTests`)**: Parses every SQL string literal inside `src/Modules/<Module>` and fails the build if any `FROM`, `JOIN`, or `INTO` clause omits the schema prefix or references a foreign schema.
4. **Runtime PostgreSQL Verification (`VerifyZeroPublicSchemaTablesAsync` + `Orbit.IntegrationTests`)**: Queries `information_schema.tables` on startup and in Testcontainers tests to assert `public` contains zero base tables.
