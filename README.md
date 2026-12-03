# Orbit — Polyglot Modular Monolith Architecture & Agentic Software Factory

**Orbit** is a production-grade **Modular Monolith** baseline and **AI Software Factory** built around the Clean Architecture boundaries, CQRS discipline, and DDD patterns of **Evently**—implemented identically across **six backend languages**:

- **`.NET 11` (C# 15)** — `src/` & `tests/` *(Flagship Reference Baseline · Native C# 15 `union Result`)*
- **`Rust`** — `runtimes/rust/` *(Multi-crate Cargo workspace · Axum · SQLx · `tokio::sync::mpsc`)*
- **`Go 1.24`** — `runtimes/go/` *(`internal/modules/*` · `net/http` · `pgx/v5` · Buffered `chan`)*
- **`TypeScript 5.8`** — `runtimes/typescript/` *(Node 24 · Hono · `pg` · `BoundedAsyncChannel`)*
- **`Python 3.13`** — `runtimes/python/` *(FastAPI · `psycopg` v3 Async Pool · `asyncio.Queue`)*
- **`Java 21 LTS`** — `runtimes/java/` *(Spring Boot 3.4 · Virtual Threads · `JdbcTemplate` · `ArchUnit`)*

Every runtime shares **the exact same architecture, infrastructure, HTTP API surface, database schemas, observability pipeline, React 19 UI, and architectural guardrails**:
- **PostgreSQL 18 Schema-per-Module Isolation** (`users`, `catalog`, `inventory`, `orders`, `shipments` — zero tables in `public`, verified statically and at runtime, with cross-language compatible `PBKDF2-HMAC-SHA512` hashes and schemas)
- **Strangler-Fig Module Reverse Proxy Gateway** (`infra/gateway/Caddyfile` — routes `/api/<module>/*` independently so any hot module can be extracted into a standalone service, even in another runtime, with zero client URL changes)
- **Pluggable Topic-Routed Bounded-Channel Service Bus** (`IEventBusTransport` defaulting to `O(1)` in-memory bounded channels per subscriber and swappable to RabbitMQ, Kafka, Azure Service Bus, or NATS via `WireBrokerEventBusTransportBase`, paired with per-module **Transactional Outbox & Idempotent Inbox**)
- **End-to-End OpenTelemetry + Local Aspire Dashboard** (`Traces` propagated across HTTP → Outbox `trace_parent` → Bounded-Channel Pub/Sub → Inbox → PostgreSQL, streaming to `http://localhost:18888`)
- **Plug-and-Play External OIDC Auth + In-App RBAC** (`AUTH_MODE=LocalJwt` for zero-setup dev/tests, or `AUTH_MODE=Oidc` for Clerk, Auth0, Entra ID, Cognito, Supabase, WorkOS, or Keycloak)
- **Polished React 19 + TailwindCSS v4 Operations Console** (`src/Web`) with live runtime detection, 1-click persona switching, EventBus telemetry, and an interactive **4-Way Concurrent Last-Unit Checkout Race** lab
- **Unified C# Black-Box Conformance Suite** (`tests/Orbit.ConformanceTests`) + **8 Polyglot Software Factory Skills** (`.agents/skills/*`) proving every language implementation satisfies identical architectural and concurrency guarantees

---

## Architecture at a Glance ("Invariant Core + Thin Language Harness")

```mermaid
flowchart TB
    Web["React 19 + TailwindCSS v4 Console (src/Web :3000)"] --> Api["Orbit API Host (:5000)\nORBIT_RUNTIME = dotnet | rust | go | typescript | python | java"]

    subgraph Monolith["Single Deployable Process (Identical Across All 6 Languages)"]
        Api --> Users["Users Module (users)"]
        Api --> Catalog["Catalog Module (catalog)"]
        Api --> Inventory["Inventory Module (inventory)"]
        Api --> Orders["Orders Module (orders)"]
        Api --> Shipments["Shipments Module (shipments)"]

        Orders -. "Sync Read: CatalogPublicApi" .-> Catalog

        Users -- "Outbox" --> Bus["Bounded-Channel Topic Router (O(1) Lookup · Isolated Queues)"]
        Catalog -- "Outbox" --> Bus
        Inventory -- "Outbox" --> Bus
        Orders -- "Outbox" --> Bus
        Shipments -- "Outbox" --> Bus

        Bus -- "Topic Subscriptions (Inbox)" --> Inventory
        Bus -- "Topic Subscriptions (Inbox)" --> Orders
        Bus -- "Topic Subscriptions (Inbox)" --> Shipments
    end

    Users & Catalog & Inventory & Orders & Shipments --> PG[("PostgreSQL 18\n5 Isolated Schemas\n0 Public Tables")]
    Monolith -- "W3C trace_parent + OTLP" --> Aspire["Aspire OpenTelemetry Dashboard (:18888)"]
```

---

## Quickstart (Docker Compose — Pick Any Language!)

1. Copy `.env.example` to `.env`:
   ```sh
   cp .env.example .env
   ```
2. Launch the complete stack (`postgres`, `api`, `web`, and `aspire-dashboard`) with `.NET 11` (default) **or any supported language**:
   ```sh
   # .NET 11 (default)
   docker compose up -d --build

   # Or swap the monolith runtime with zero infra, schema, or UI changes:
   ORBIT_RUNTIME=rust docker compose up -d --build
   ORBIT_RUNTIME=go docker compose up -d --build
   ORBIT_RUNTIME=typescript docker compose up -d --build
   ORBIT_RUNTIME=python docker compose up -d --build
   ORBIT_RUNTIME=java docker compose up -d --build
   ```
3. Open the endpoints:
   - **Operations Console (React + TailwindCSS)**: `http://localhost:3000`
   - **API OpenAPI Spec**: `http://localhost:5000/openapi/v1.json` (plus Scalar UI at `http://localhost:5000/scalar/v1` on `.NET 11`)
   - **Liveness & Per-Schema Readiness**: `http://localhost:5000/health` · `http://localhost:5000/ready`
   - **Live Architecture & EventBus Telemetry**: `http://localhost:5000/api/system/architecture`
   - **OpenTelemetry Traces, Logs & Metrics (Aspire Dashboard)**: `http://localhost:18888`

### Seeded Demo Personas (Development)

The React UI includes a 1-click **Persona Switcher** in the header (backed by real `POST /api/users/login` JWT issuance and RBAC permissions across every runtime):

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
| **Users** | `users` | `User`, `Role`, `Permission` | Issues JWTs, resolves RBAC permissions, publishes `UserRegisteredIntegrationEvent` & `UserProfileUpdatedIntegrationEvent`. |
| **Catalog** | `catalog` | `Category`, `Product` | Exposes `CatalogPublicApi` for active SKU/price snapshotting; publishes `ProductPublishedIntegrationEvent`, `ProductPriceUpdatedIntegrationEvent`, `ProductDiscontinuedIntegrationEvent`. |
| **Inventory** | `inventory` | `StockItem`, `StockReservation`, `StockMovement` | Subscribes to Catalog, Orders, and Shipments events; executes deadlock-free `SELECT *, xmin ... FOR UPDATE` stock reservations; publishes `OrderStockReservedIntegrationEvent`, `OrderStockRejectedIntegrationEvent`, `LowStockDetectedIntegrationEvent`. |
| **Orders** | `orders` | `Customer`, `Order`, `OrderItem` | Maintains local `Customer` projection; validates SKUs via `CatalogPublicApi`; confirms orders on `OrderStockReserved` or compensates to `StockRejected` on `OrderStockRejected`. |
| **Shipments** | `shipments` | `Shipment`, `ShipmentItem` | Automatically creates warehouse pick-lists on `OrderStockReserved`; cancels pending shipments on `OrderCancelled`; publishes `ShipmentDispatchedIntegrationEvent` & `ShipmentDeliveredIntegrationEvent`. |

---

## Local Development, Guardrails & Polyglot Conformance Gates

```powershell
# Fast inner-loop gate (.NET 11 default, or -Runtime <rust|go|typescript|python|java|all>)
./scripts/verify.ps1 -Fast -SkipWeb
./scripts/verify.ps1 -Runtime all -Fast -SkipWeb

# Full .NET 11 verification gate (Testcontainers PostgreSQL 18 + React UI build)
./scripts/verify.ps1

# Unified Black-Box Conformance Suite across ALL 6 language containers against PostgreSQL 18
./scripts/verify.ps1 -Runtime all -Conformance

# Inspect all 6 runtimes or run the <200ms cross-language SQL schema auditor directly
dotnet run scripts/PolyglotCli.cs -- list
dotnet run scripts/PolyglotCli.cs -- audit-sql --runtime all
```

On Linux/macOS:

```sh
./scripts/verify.sh --fast --skip-web
./scripts/verify.sh --runtime all --fast --skip-web
./scripts/verify.sh --runtime all --conformance
```

---

## Agentic Software Factory (`AGENTS.md` + `.agents/skills/`)

This repository is structured as a reusable **Polyglot Software Factory** for AI coding agents (Antigravity, Claude Code, Cursor, Codex, Copilot):

- **[AGENTS.md](AGENTS.md)** (+ scoped rules in `src/Modules/AGENTS.md`, `runtimes/AGENTS.md`, `tests/AGENTS.md`, and `src/Web/AGENTS.md`) defines non-negotiable architectural invariants and routes agents to specialized skills.
- **[.agents/skills/](.agents/skills/)**:
  - `domain-adaptation` — Turn this baseline into **any new SaaS/enterprise domain** or strangle an existing monolith.
  - `scaffold-module` — Scaffold a new module end-to-end via `./scripts/new-module.ps1` / `./scripts/new-module.sh` (`-Runtime dotnet|rust|go|typescript|python|java`).
  - `add-vertical-slice` — Implement DDD aggregates, commands, schema-scoped queries, and HTTP endpoints.
  - `cross-module-messaging` — Wire Outbox -> Bounded-Channel Topic Pub/Sub -> Idempotent Inbox flows.
  - `configure-auth-idp` — Drop in Clerk, Auth0, Entra ID, Cognito, Supabase, or Keycloak via OIDC + JIT provisioning.
  - `database-migrations` — Manage per-module PostgreSQL 18 schemas, `xmin` tokens, and `FOR UPDATE` locks.
  - `verify-architecture` — Run static architecture/SQL guardrails and black-box conformance suites across all 6 languages.
  - `frontend-feature` — Extend the shared React + TailwindCSS console.

## Deep-Dive Documentation

- [Polyglot Architecture: Invariant Core + Thin Language Harness](docs/polyglot-architecture.md)
- [Pluggable Event Bus: Bounded Channels to RabbitMQ, Kafka & NATS](docs/pluggable-event-bus.md)
- [Zero-Downtime Module Extraction via Strangler-Fig Gateway](docs/service-extraction-gateway.md)
- [Runtime Conformance & Wire Specification](docs/runtime-conformance-spec.md)
- [Architecture & Schema Ownership](docs/architecture-overview.md)
- [Custom `System.Threading.Channels` Topic Pub/Sub & Outbox/Inbox](docs/messaging-and-channels-bus.md)
- [Software Factory & Domain Adaptation Guide](docs/software-factory-guide.md)
- [Contributing Guide](CONTRIBUTING.md)
