# Orbit Polyglot Runtimes (`runtimes/*`) — Universal Architectural Rules

Every runtime under `runtimes/<language>/` implements the **exact same Orbit Modular Monolith** ("Invariant Core + Thin Language Harness"):

1. **Identical 5 Bounded Contexts, Clean Architecture Layers & Vertical Slice Folders**:
   - Modules: `users`, `catalog`, `inventory`, `orders`, `shipments` (+ `common` shared kernel + `api` composition root).
   - Layers inside every module: `domain`, `integration_events` (+ `public_api` on `catalog`), `application`, `presentation`, `infrastructure`.
   - Inside `application`, organize every use case in `<feature-group>/<use-case>/` with separate files per type (command/query, validator, handler, response, domain/integration event handlers). Mirror `<feature-group>/` with per-use-case endpoint files in `presentation`, and keep `domain`, `integration_events`, and `infrastructure` split into clean per-concept folders and per-type files.
   - **Never** import another module's `domain`, `application`, `presentation`, or `infrastructure`. Only `api` may import module `infrastructure`.
2. **Identical PostgreSQL 18 Schema-per-Module Isolation**:
   - Schemas: `users`, `catalog`, `inventory`, `orders`, `shipments` — **zero tables in `public`** (verified statically and at startup).
   - Every SQL `FROM`, `JOIN`, `INTO`, and `UPDATE` statement in a module MUST explicitly qualify `<module_schema>.<table>` and NEVER reference another module's schema.
   - Contended stock reservations use `SELECT *, xmin FROM inventory.stock_items WHERE product_id = ANY(...) ORDER BY product_id FOR UPDATE`.
3. **Identical Topic-Routed Bounded-Channel Pub/Sub + Outbox/Inbox**:
   - Domain events commit atomically to `<schema>.outbox_messages` (carrying W3C `trace_parent`), pulse an instant per-module wakeup channel, route in `O(1)` to per-subscriber bounded queues (`tokio::sync::mpsc`, Go `chan`, Node `AsyncChannel`, Python `asyncio.Queue`, Java `LinkedBlockingQueue`), and execute idempotently via `<schema>.inbox_message_consumers`.
4. **Identical Wire Contract, Auth, OpenTelemetry & Guardrail Suite**:
   - Exposes the exact 37 HTTP endpoints on `:8080` (routed behind Traefik v3 on host `:5000`), RFC 7231/9457 `ProblemDetails`, `PBKDF2-HMAC-SHA512` + `HS256` JWT / OIDC RBAC, standard OTLP (`:4317`/`:4318`) telemetry for Grafana `otel-lgtm` (`:3001`), and ships automated module-isolation, layer-purity, and SQL schema-per-module architecture tests plus a zero-warning compiler/linter gate.
