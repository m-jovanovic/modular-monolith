# Orbit — Modular Monolith Architecture & Agentic Software Factory (.NET 11)

**Orbit** is a production-grade **.NET 11 Modular Monolith** baseline and **AI Software Factory** designed around the coding standards, Clean Architecture module boundaries, and DDD patterns of **Evently**.

It pairs a rich B2B Commerce & Fulfillment domain (**Users**, **Catalog**, **Inventory**, **Orders**, **Shipments**) with:
- **PostgreSQL 18 Schema-per-Module Isolation** (`users`, `catalog`, `inventory`, `orders`, `shipments` — zero tables in `public`, verified statically and at runtime)
- **Custom Topic-Routed `System.Threading.Channels` Service Bus** (`Orbit.Common.EventBus`) paired with per-module **Transactional Outbox & Idempotent Inbox**
- **End-to-End OpenTelemetry + Local Aspire Dashboard** (`Traces` propagated across HTTP → Outbox `trace_parent` → Channels Pub/Sub → Inbox → `Npgsql`, plus `Metrics` and `Structured Logs` streaming to `http://localhost:18888` in both Docker and local `dotnet run`)
- **Plug-and-Play External OIDC Auth + In-App RBAC** (`AUTH_MODE=LocalJwt` for zero-setup dev/tests, or `AUTH_MODE=Oidc` for drop-in Clerk, Auth0, Entra ID, Cognito, Supabase, WorkOS, or Keycloak with Just-In-Time user provisioning)
- **CQRS Persistence Split** (EF Core 11 + `snake_case` + `xmin` / `FOR UPDATE` locks on writes; Dapper on schema-scoped reads)
- **Polished React 19 + TailwindCSS v4 Operations Console** (`src/Web`) with 1-click persona switching, live EventBus telemetry, and an interactive **4-Way Concurrent Last-Unit Checkout Race** lab
- **Software Factory `AGENTS.md` + `.agents/skills/*`** allowing AI coding agents to extend this system—or re-target the entire baseline to any business domain—deterministically

---

## Architecture at a Glance

```mermaid
flowchart TB
    Web["React 19 + TailwindCSS v4 Console (src/Web)"] --> Api["Orbit.Api Host (src/Api)"]

    subgraph Monolith["Single Deployable Process (.NET 11)"]
        Api --> Users["Users Module (users)"]
        Api --> Catalog["Catalog Module (catalog)"]
        Api --> Inventory["Inventory Module (inventory)"]
        Api --> Orders["Orders Module (orders)"]
        Api --> Shipments["Shipments Module (shipments)"]

        Orders -. "Sync Read: ICatalogPublicApi" .-> Catalog

        Users -- "Outbox" --> Bus["Orbit.Common.EventBus (System.Threading.Channels Topic Router)"]
        Catalog -- "Outbox" --> Bus
        Inventory -- "Outbox" --> Bus
        Orders -- "Outbox" --> Bus
        Shipments -- "Outbox" --> Bus

        Bus -- "Topic Subscriptions (Inbox)" --> Inventory
        Bus -- "Topic Subscriptions (Inbox)" --> Orders
        Bus -- "Topic Subscriptions (Inbox)" --> Shipments
    end

    Users --> PG[("PostgreSQL 18\n5 Isolated Schemas\n0 Public Tables")]
    Catalog --> PG
    Inventory --> PG
    Orders --> PG
    Shipments --> PG
```

---

## Quickstart (Docker Compose)

1. Copy `.env.example` to `.env` (or customize ports/secrets):
   ```sh
   cp .env.example .env
   ```
2. Build and launch the complete stack (`postgres`, `api` from [src/Api/Dockerfile](src/Api/Dockerfile), `web`, and `aspire-dashboard` for OpenTelemetry):
   ```sh
   docker compose up -d --build
   ```
3. Open the endpoints:
   - **Operations Console (React + TailwindCSS)**: `http://localhost:3000`
   - **API Scalar / OpenAPI Docs**: `http://localhost:5000/scalar/v1` (`http://localhost:5000/openapi/v1.json`)
   - **Liveness & Per-Schema Readiness**: `http://localhost:5000/health` · `http://localhost:5000/ready`
   - **Live Architecture & EventBus Telemetry**: `http://localhost:5000/api/system/architecture`
   - **OpenTelemetry Traces, Logs & Metrics (Aspire Dashboard)**: `http://localhost:18888`

### Seeded Demo Personas (Development)

The React UI includes a 1-click **Persona Switcher** in the header (backed by real `POST /api/users/login` JWT issuance and RBAC permissions):

| Persona | Role | Email | Password |
| :--- | :--- | :--- | :--- |
| **Platform Admin** | `Admin` | `admin@orbit.io` | `Orbit!Admin123` |
| **Catalog Manager** | `CatalogManager` | `catalog@orbit.io` | `Orbit!Catalog123` |
| **Warehouse Operator** | `WarehouseOperator` | `warehouse@orbit.io` | `Orbit!Warehouse123` |
| **B2B Buyer** | `Customer` | `buyer@orbit.io` | `Orbit!Buyer123` |

---

## Domain Modules & Event Choreography

| Module | PostgreSQL Schema | Core Aggregates | Cross-Module Interactions |
| :--- | :--- | :--- | :--- |
| **Users** | `users` | `User`, `Role`, `Permission` | Issues JWTs, implements `IPermissionService`, publishes `UserRegisteredIntegrationEvent` & `UserProfileUpdatedIntegrationEvent`. |
| **Catalog** | `catalog` | `Category`, `Product` | Exposes `ICatalogPublicApi` for active SKU/price snapshotting; publishes `ProductPublishedIntegrationEvent`, `ProductPriceUpdatedIntegrationEvent`, `ProductDiscontinuedIntegrationEvent`. |
| **Inventory** | `inventory` | `StockItem`, `StockReservation`, `StockMovement` | Subscribes to Catalog, Orders, and Shipments events; executes deadlock-free `SELECT *, xmin ... FOR UPDATE` stock reservations; publishes `OrderStockReservedIntegrationEvent`, `OrderStockRejectedIntegrationEvent`, `LowStockDetectedIntegrationEvent`. |
| **Orders** | `orders` | `Customer`, `Order`, `OrderItem` | Maintains local `Customer` projection; validates SKUs via `ICatalogPublicApi`; confirms orders on `OrderStockReserved` or compensates to `StockRejected` on `OrderStockRejected`. |
| **Shipments** | `shipments` | `Shipment`, `ShipmentItem` | Automatically creates warehouse pick-lists on `OrderStockReserved`; cancels pending shipments on `OrderCancelled`; publishes `ShipmentDispatchedIntegrationEvent` & `ShipmentDeliveredIntegrationEvent`. |

---

## Local Development & Quality Gates

Install the **.NET 11 SDK** ([global.json](global.json)), **Node.js 22+**, and **Docker**.

```powershell
# Fast inner-loop gate (~5s, zero Docker needed: Build + 49 Architecture/Schema tests + Unit tests)
./scripts/verify.ps1 -Fast -SkipWeb

# Full verification gate (adds Testcontainers PostgreSQL 17 saga/concurrency tests + React UI build)
./scripts/verify.ps1
```

On Linux/macOS:

```sh
./scripts/verify.sh --fast --skip-web
./scripts/verify.sh
```

---

## Agentic Software Factory (`AGENTS.md` + `.agents/skills/`)

This repository is structured as a reusable **Software Factory** for AI coding agents (Antigravity, Claude Code, Cursor, Codex, Copilot):

- **[AGENTS.md](AGENTS.md)** (+ scoped rules in `src/Modules/AGENTS.md`, `tests/AGENTS.md`, and `src/Web/AGENTS.md`) defines non-negotiable architectural invariants and routes agents to specialized skills.
- **[.agents/skills/](.agents/skills/)**:
  - `domain-adaptation` — Turn this baseline into **any new SaaS/enterprise domain** or strangle an existing monolith.
  - `scaffold-module` — Scaffold a new module end-to-end via `./scripts/new-module.ps1` / `./scripts/new-module.sh`.
  - `add-vertical-slice` — Implement DDD aggregates, EF Core commands, Dapper queries, and Minimal API endpoints.
  - `cross-module-messaging` — Wire Outbox -> `System.Threading.Channels` Topic Pub/Sub -> Idempotent Inbox flows.
  - `configure-auth-idp` — Drop in Clerk, Auth0, Entra ID, Cognito, Supabase, or Keycloak via OIDC + JIT provisioning.
  - `database-migrations` — Manage per-module PostgreSQL 18 schemas, `xmin` tokens, and EF Core migrations.
  - `verify-architecture` — Run quality gates and diagnose architecture/schema test failures.
  - `frontend-feature` — Extend the React + TailwindCSS console.

## Deep-Dive Documentation

- [Architecture & Schema Ownership](docs/architecture-overview.md)
- [Custom `System.Threading.Channels` Topic Pub/Sub & Outbox/Inbox](docs/messaging-and-channels-bus.md)
- [Software Factory & Domain Adaptation Guide](docs/software-factory-guide.md)
- [Contributing Guide](CONTRIBUTING.md)
