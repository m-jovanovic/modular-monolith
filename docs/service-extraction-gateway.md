# Moving a Module into Its Own Service

The module boundaries make this possible, but it is a project, not a setting. Pointing the gateway at a second copy of the app is **not** enough: both processes would run every module, share the RabbitMQ queues, and write to two different databases. [What goes wrong](#why-changing-the-upstream-is-not-enough) lists the results.

Extract a module when you have a measured reason, such as separate scaling, separate deployment or a separate team. Until then, run more replicas of the whole app.

## What the template gives you

| Already in place | What it saves you |
| :--- | :--- |
| Modules use each other only through `Contracts` | You can see every dependency you have to replace |
| One PostgreSQL schema per module, no cross-schema SQL or foreign keys | The schema can move to another database |
| Outbox, inbox and a RabbitMQ transport | Events survive a restart and duplicates are ignored |
| A gateway route per module (`/api/<module>/*`) | Client URLs don't change |

Every runtime uses the same topics, payloads, schemas and HTTP API, so the new service can be in another language.

## What you have to add first

1. **A way to run only some modules in a process.** Every process currently starts all five. The setting has to control the module's endpoints, event subscriptions, outbox workers, migrations and `/ready` check. Refuse to start with a partial list on the in-memory bus, because events would never reach the other process.
2. **Permissions over HTTP.** Each request reads the user's permissions from the `users` schema, which the new service doesn't have. Add an endpoint that returns the caller's permissions, and call it from the new service with a short cache.
3. **A replacement for each synchronous call.** `Orders` calls `CatalogPublicApi` in-process when an order is placed. If either of them moves, that call becomes HTTP, with a timeout and a decision about what happens when it fails. `Inventory` and `Shipments` have no such call, so they are the easiest to move.
4. **A test that runs both processes.** Place orders through the gateway and check that each one reaches a final status and that stock never goes negative.

## Steps, with Inventory as the example

The module's API is unavailable from step 2 until step 5. Orders placed in that time wait in RabbitMQ and stay in `PendingStock` until the new service starts. Rehearse this on a copy of your data.

1. **Move the whole app to RabbitMQ** with `EVENTBUS_TRANSPORT=RabbitMq` and every module still running. This creates the durable queues, which then hold events for a module that isn't running. See [pluggable-event-bus.md](./pluggable-event-bus.md).
2. **Restart the app without Inventory.** Nothing writes to the `inventory` schema any more. Events it hadn't published yet move with its outbox table.
3. **Copy the schema.** Roles, extensions and other database-level objects are not in a schema dump:

   ```sh
   pg_dump --schema=inventory "$MONOLITH_DB_URL" | psql -v ON_ERROR_STOP=1 "$INVENTORY_DB_URL"
   ```

   The `catalog` schema also needs `CREATE EXTENSION pg_trgm` in the new database first.
4. **Start the new service** with only Inventory, the new database, the same RabbitMQ and the same `JWT_SECRET_KEY` or `AUTH_OIDC_AUTHORITY`. It starts on the waiting events.
5. **Point the gateway at it:**

   ```sh
   INVENTORY_UPSTREAM=http://inventory-service:8080 docker compose up -d gateway
   ```

   Compose recreates the gateway container for this, so all requests can fail for a moment.
6. **Keep the old schema** until you are sure, then drop it.

**Going back:** before step 4, start the app with all modules again. After step 4 the new database holds the latest stock, so you have to stop the service and copy the schema back. Changing the upstream alone would serve old data.

## Why changing the upstream is not enough

This was tested with two Go processes on RabbitMQ, both running every module, with separate databases:

- Both processes read the same queues, so each event went to only one of them. Of 44 orders, 24 were confirmed and 20 stayed in `PendingStock`, with no warning and no dead letter.
- Stock was reserved in both databases. A product with 2 units ended up with 4 reserved.
- The administrator got `403` from the new process, because its `users` schema was empty.
- With Catalog, orders kept using the price in the old database.

## Gateway routes

Traefik routes each path to an upstream that defaults to the app itself. It also starts the trace that continues through the outbox, event bus and inbox.

| Route | Upstream variable |
| :--- | :--- |
| `/api/users/*` | `USERS_UPSTREAM` |
| `/api/catalog/*` | `CATALOG_UPSTREAM` |
| `/api/inventory/*` | `INVENTORY_UPSTREAM` |
| `/api/orders/*` | `ORDERS_UPSTREAM` |
| `/api/shipments/*` | `SHIPMENTS_UPSTREAM` |
| Everything else (`/health`, `/ready`, `/openapi/*`, `/api/system/*`) | `SYSTEM_UPSTREAM` |

Each route adds an `X-ModularMonolith-Module` header. The routes are in `infra/gateway/dynamic/routes.yml`.
