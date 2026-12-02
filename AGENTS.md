# Orbit — Agentic Modular Monolith Playbook

Orbit is a production-grade **.NET 11 Modular Monolith** baseline and **Software Factory** engineered for autonomous AI coding agents and human teams. Coding conventions, Clean Architecture layering, functional `Result<T>` handling, CQRS separation, and Outbox/Inbox messaging follow the Evently modular monolith standard.

## 1. Golden Architectural Rules (Non-Negotiable)

1. **Strict Module Isolation**: Each module under `src/Modules/<Module>/` is an independent Bounded Context (`Domain`, `Application`, `Presentation`, `Infrastructure`, `IntegrationEvents`, and optional `PublicApi`). Never reference another module's `Domain`, `Application`, `Presentation`, or `Infrastructure` projects.
2. **Schema-per-Module in PostgreSQL**: Every module owns an exclusive PostgreSQL schema (`users`, `catalog`, `inventory`, `orders`, `shipments`). **Zero tables are permitted in `public`.** Every Dapper SQL statement MUST qualify tables with the owning module's schema (`FROM orders.orders`) and NEVER read or join another module's schema.
3. **CQRS Persistence Split**:
   - **Commands (Writes)**: Rich DDD aggregates persisted through the module's EF Core `DbContext` (`UseSnakeCaseNamingConvention()`, `xmin` concurrency tokens, `FOR UPDATE` row locks for contended resources).
   - **Queries (Reads)**: Fast projections using `Dapper` via `IDbConnectionFactory` strictly against the module's own schema.
4. **In-Memory Topic Pub/Sub + Outbox/Inbox**:
   - Modules communicate asynchronously by raising `IDomainEvent` on aggregates -> persisted atomically to `<schema>.outbox_messages` via `InsertOutboxMessagesInterceptor` -> published to `IEventBus` (`Orbit.Common.EventBus`, backed by topic-routed `System.Threading.Channels` queues — **never broadcast fan-out**) -> consumed idempotently via `AddIdempotentIntegrationEventHandler<TEvent, THandler, TDbContext>("<module>.<topic>")` backed by `<schema>.inbox_message_consumers`.
   - Synchronous cross-module calls (`*.PublicApi`) are reserved strictly for immediate read-only validation/snapshotting when eventual consistency is insufficient (e.g., `ICatalogPublicApi` during order placement).
5. **Result Pattern Over Exceptions**: Expected domain and validation failures return `Result` / `Result<T>` (`Error.Problem`, `Error.NotFound`, `Error.Conflict`, `ValidationError`) mapped to RFC 9457 `ProblemDetails` via `ApiResults.Problem`. Reserve exceptions for unexpected infrastructure faults.
6. **Zero-Warning Build & Guardrails**: `TreatWarningsAsErrors=true` and `SonarAnalyzer.CSharp` are active across the entire solution. Never weaken `Orbit.ArchitectureTests` to make a failing change pass.

## 2. Module Ownership & Schema Map

| Module | Schema | Responsibility | Published Seams | Subscribed Topics |
| :--- | :--- | :--- | :--- | :--- |
| **Users** | `users` | Accounts, PBKDF2 credentials, JWT issuance, Roles & RBAC `IPermissionService`. | `Users.IntegrationEvents` | — |
| **Catalog** | `catalog` | Categories, SKUs, pricing, lifecycle (`Draft` -> `Active` -> `Discontinued`). | `Catalog.IntegrationEvents`, `Catalog.PublicApi` (`ICatalogPublicApi`) | — |
| **Inventory** | `inventory` | Warehouse stock, `FOR UPDATE` order stock reservations, movements, low-stock alerts. | `Inventory.IntegrationEvents` | `product-published`, `product-discontinued`, `order-placed`, `order-cancelled`, `shipment-dispatched` |
| **Orders** | `orders` | Local customer projection, purchase orders, stock confirmation / `StockRejected` saga compensation. | `Orders.IntegrationEvents` | `user-registered`, `user-profile-updated`, `order-stock-reserved`, `order-stock-rejected`, `shipment-dispatched`, `shipment-delivered` |
| **Shipments** | `shipments` | Warehouse fulfillment (`Pending` -> `Picking` -> `Packed` -> `Dispatched` -> `Delivered`). | `Shipments.IntegrationEvents` | `order-stock-reserved`, `order-cancelled` |

## 3. Software Factory Skills Routing

Activate the matching skill in `.agents/skills/` before executing multi-step tasks:

| Task / Goal | Skill to Read First |
| :--- | :--- |
| Adapt or re-target this repo to a **new business domain** or modularize an **existing codebase** | `.agents/skills/domain-adaptation/SKILL.md` |
| Scaffold a **new module** end-to-end (projects, schema, DbContext, migrations, tests) | `.agents/skills/scaffold-module/SKILL.md` |
| Implement a **Command, Query, Domain behavior, or Minimal API Endpoint** | `.agents/skills/add-vertical-slice/SKILL.md` |
| Wire **Integration Events** over the Channels Pub/Sub Bus or expose a `PublicApi` | `.agents/skills/cross-module-messaging/SKILL.md` |
| Configure **External OIDC Identity Providers** (Clerk, Auth0, Entra, Cognito, Keycloak) | `.agents/skills/configure-auth-idp/SKILL.md` |
| Add/modify **EF Core entities, migrations, or Dapper SQL** under schema rules | `.agents/skills/database-migrations/SKILL.md` |
| Run quality gates, diagnose **ArchitectureTest** failures, or verify concurrency | `.agents/skills/verify-architecture/SKILL.md` |
| Add or update views in the **React + TailwindCSS** operations UI (`src/Web`) | `.agents/skills/frontend-feature/SKILL.md` |

## 4. Verification Commands

Run fast inner-loop checks (Build + 49 Architecture/Schema tests + Unit tests in ~5s):

```powershell
# PowerShell (Windows / Cross-platform)
./scripts/verify.ps1 -Fast -SkipWeb

# Bash (Linux / macOS / CI)
./scripts/verify.sh --fast --skip-web
```

Run the full quality gate (including Testcontainers PostgreSQL 17 integration tests and React + TailwindCSS production build):

```powershell
./scripts/verify.ps1
# or: ./scripts/verify.sh
```

Run the complete containerized stack (`postgres`, `api` from `src/Api/Dockerfile`, `web`, `aspire-dashboard`):

```sh
cp .env.example .env
docker compose up -d --build
```
