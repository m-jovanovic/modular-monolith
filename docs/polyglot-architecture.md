# Polyglot Modular Monolith Architecture — Invariant Core + Thin Language Harness

Orbit applies the **exact same Modular Monolith architecture, PostgreSQL 18 schema isolation, bounded-channel topic pub/sub choreography, OpenTelemetry observability, HTTP API surface, and automated architectural guardrails** across six backend languages:

1. **`.NET 11` (C# 14)** — `src/` & `tests/` *(Flagship Reference Baseline)*
2. **`Rust`** — `runtimes/rust/` *(Cargo Workspace: common crates + one `orbit-modules` crate · Axum · SQLx · Tokio Bounded MPSC)*
3. **`Go 1.24`** — `runtimes/go/` *(`internal/modules/*` · `net/http` · `pgx/v5` · Native Buffered `chan`)*
4. **`TypeScript 5.8`** — `runtimes/typescript/` *(Node 24 · Hono · `pg`/`postgres` · `BoundedAsyncChannel`)*
5. **`Python 3.13`** — `runtimes/python/` *(FastAPI · `psycopg` v3 Async Pool · `asyncio.Queue`)*
6. **`Java 21 LTS`** — `runtimes/java/` *(Spring Boot 3.4 · Virtual Threads · `JdbcTemplate` · `LinkedBlockingQueue`)*

---

## 1. The 80/20 Principle: Invariant Core vs. Language Harness

Most teams assume switching languages requires inventing a new architecture. In an **Agentic Software Factory**, **80% of the system is runtime-invariant**:

```mermaid
flowchart TB
    Web["Shared React 19 + TailwindCSS v4 Console (src/Web :3000)"] --> GW["Traefik v3 Edge Gateway (:5000)\nPer-Module Strangler-Fig Routers + OTLP Spans"]
    GW --> Contract["Identical 41-Endpoint HTTP + RFC 9457 ProblemDetails Contract (:8080)"]

    subgraph Swap["Drop-In Monolith Host (ORBIT_RUNTIME=dotnet|rust|go|typescript|python|java)"]
        Contract --> M1["Users (users)"]
        Contract --> M2["Catalog (catalog)"]
        Contract --> M3["Inventory (inventory)"]
        Contract --> M4["Orders (orders)"]
        Contract --> M5["Shipments (shipments)"]
        M1 & M2 & M3 & M4 & M5 <--> Bus["O(1) Topic Router + Per-Subscriber Bounded Queues + Outbox/Inbox"]
    end

    Swap --> PG[("PostgreSQL 18 (:5432)\n5 Schemas · 0 Public Tables\nSELECT *, xmin ... FOR UPDATE")]
    GW & Swap --> OTel["Grafana OpenTelemetry LGTM (:3001 / OTLP :4317 & :4318)\nTempo Traces · Loki Logs · Prometheus Metrics · Grafana MCP"]
    Conf["Orbit.ConformanceTests (C# Black-Box Harness)"] -. "Verifies Every Container" .-> Swap
```

### What Never Changes (The 80% Invariant Core)
- **Bounded Contexts**: `Users`, `Catalog`, `Inventory`, `Orders`, and `Shipments`, each with a public `Contracts` surface (integration events + `Catalog`'s read-only public API) and private `Domain`, `Features`, and `Database` parts. (.NET, Go and Rust have moved to this shape; TypeScript, Python and Java still use the older `Domain`/`IntegrationEvents`/`Application`/`Presentation`/`Infrastructure` layering until they are ported.)
- **PostgreSQL 18 Schema-per-Module**: Every module owns an exclusive schema (`users`, `catalog`, `inventory`, `orders`, `shipments`) with its own `outbox_messages`, `outbox_message_consumers`, `inbox_messages`, `inbox_message_consumers`, and migration history. **`public` contains zero base tables.**
- **Cross-Runtime Cryptography & Auth**: `PBKDF2-HMAC-SHA512` (`100,000` iterations, 16-byte salt, 32-byte key, `<HEX_HASH>-<HEX_SALT>`) and `HS256` JWTs / external OIDC JIT provisioning work identically across all 6 runtimes—you can register a user or place an order in `.NET 11` and hot-swap `ORBIT_RUNTIME=rust` against the same PostgreSQL volume without re-seeding.
- **Deterministic `FOR UPDATE` Stock Locking**: Contended multi-line reservations sort `product_id` ascending and lock `inventory.stock_items` with `FOR UPDATE` inside an all-or-nothing transaction, guaranteeing zero deadlocks and zero overselling under concurrent checkout bursts.
- **W3C `traceparent` Propagation**: Incoming trace context starts at the Traefik v3 gateway (`Orbit.Gateway`), is persisted into `<schema>.outbox_messages.trace_parent`, and links across background Outbox dispatch, bounded-channel routing, and idempotent Inbox execution into the local Grafana OpenTelemetry LGTM stack (`http://localhost:3001`, queryable by agents via `mcp/grafana` or TraceQL/LogQL/PromQL).

---

## 2. Thin Language Harness Matrix (The 20% Adapter Layer)

| Capability | `.NET 11` (`src/`) | `Rust` (`runtimes/rust/`) | `Go 1.24` (`runtimes/go/`) | `TypeScript` (`runtimes/typescript/`) | `Python 3.13` (`runtimes/python/`) | `Java 21` (`runtimes/java/`) |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Module Boundary Unit** | Namespaces in folders of the `Orbit.Api` project (`src/Api/Modules/<M>`) | `crates/modules/src/<m>/{contracts,domain,features,database}` folders of the `orbit-modules` crate | `internal/modules/<m>/{contracts,domain,features,database}` packages | Strict TS Directories | `orbit.modules.<m>.<layer>` | `io.orbit.modules.<m>.<layer>` |
| **HTTP Host** | ASP.NET Core Minimal API | `axum` 0.8 + `tower-http` | `net/http` (`ServeMux`) | `Hono` (`@hono/node-server`) | `FastAPI` + `uvicorn` | Spring Boot 3.4 MVC |
| **PostgreSQL Driver** | EF Core 11 + Dapper + `Npgsql` | `sqlx` (`postgres`) | `jackc/pgx/v5` (`pgxpool`) | `pg` / `postgres` | `psycopg` v3 `AsyncConnectionPool` | `JdbcTemplate` + `postgresql` |
| **Bounded Topic Queue** | `System.Threading.Channels` | `tokio::sync::mpsc::channel` | Buffered `chan Envelope` | `BoundedAsyncChannel<T>` | `asyncio.Queue(maxsize)` | `LinkedBlockingQueue<T>` + Virtual Threads |
| **Architecture Guardrail** | `NetArchTest.Rules` (namespace rules) + `.csproj` DAG | `architecture-tests` (module path + crate graph checks) | `go/parser` + `go/ast` | TypeScript Compiler API (`ts.createSourceFile`) | Python `ast` Import Scanner | `ArchUnit` (`archunit-junit5`) |
| **Static SQL Guardrail** | `SchemaPerModuleTests` + `PolyglotCli.cs` | Rust SQL Literal Scanner + `PolyglotCli.cs` | Go AST SQL Scanner + `PolyglotCli.cs` | TS Template/Literal SQL Scanner + `PolyglotCli.cs` | Python AST SQL Scanner + `PolyglotCli.cs` | Java Source SQL Scanner + `PolyglotCli.cs` |
| **Zero-Warning Gate** | `TreatWarningsAsErrors` + `SonarAnalyzer` | `cargo clippy -- -D warnings` | `go vet ./...` | `tsc --noEmit` (`strict: true`) | `ruff check` + `compileall` | `javac -Xlint:all -Werror` |

---

## 3. Running, Verifying & Conformance-Testing Any Runtime

### Switch the Docker Compose Stack to Any Language
```sh
# Default (.NET 11)
docker compose up -d --build

# Run the exact same stack powered by Rust, Go, TypeScript, Python, or Java 21:
ORBIT_RUNTIME=rust docker compose up -d --build
ORBIT_RUNTIME=go docker compose up -d --build
ORBIT_RUNTIME=typescript docker compose up -d --build
ORBIT_RUNTIME=python docker compose up -d --build
ORBIT_RUNTIME=java docker compose up -d --build
```

### Run Inner-Loop Guardrails & Unit Tests Per Language
```powershell
# PowerShell
./scripts/verify.ps1 -Runtime rust -Fast -SkipWeb
./scripts/verify.ps1 -Runtime go -Fast -SkipWeb
./scripts/verify.ps1 -Runtime typescript -Fast -SkipWeb
./scripts/verify.ps1 -Runtime python -Fast -SkipWeb
./scripts/verify.ps1 -Runtime java -Fast -SkipWeb
./scripts/verify.ps1 -Runtime all -Fast -SkipWeb
```

```sh
# Bash / Linux / macOS / CI
./scripts/verify.sh --runtime all --fast --skip-web
```

### Run the Unified Black-Box Conformance Suite (`Orbit.ConformanceTests`)
`tests/Orbit.ConformanceTests` boots each runtime's container image against an isolated `postgres:18-alpine` container via Testcontainers and verifies:
1. `0` base tables in `public` and complete per-schema Outbox/Inbox/Migration isolation across `users`, `catalog`, `inventory`, `orders`, and `shipments`.
2. `/health`, `/ready` (`5/5` schema checks), `/openapi/v1.json`, `/api/system/demo-personas`, and `/api/system/architecture` (`13` active bounded-channel subscriptions).
3. Seeded catalog and inventory balances, including stock provisioning when a draft product is published.
4. Cross-runtime Argon2id password verification, JWT authorization (`401`/`403`), role promotion, customer projection and validation responses.
5. Full Catalog -> Inventory -> Orders -> Shipments saga, shortage compensation (`StockRejected`), and W3C `traceparent` persistence into `orders.outbox_messages.trace_parent`.
6. **5-Way Concurrent Last-Unit Checkout Race** (`1 Confirmed` winner, `4 StockRejected` losers, `0` oversold units, `0` dead-letters).
7. **Multi-Subscriber Order Cancellation** releasing reserved warehouse stock and cancelling pending shipments simultaneously.
8. **Supplier receiving** with duplicate delivery references, competing receipts for the final units, cancellation of the unreceived balance, and reconciliation of stock and movement records.

```powershell
# Verify a single runtime or all 6 runtimes end-to-end:
./scripts/verify.ps1 -Runtime rust -Fast -SkipWeb -Conformance
./scripts/verify.ps1 -Runtime all -Conformance
```
