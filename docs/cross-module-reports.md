# Reports Across Modules

A module may not read another module's tables, so a question such as "how long does an order take to arrive, per country?" has no single query: Orders knows the country and when the order was placed, Shipments knows when it was dispatched and delivered.

The answer is to keep a copy of the facts the report needs, in a schema the report owns, and query that. This guide builds that report. The code is Go; every other runtime has the same parts.

## Choose where the copy lives

- **One fact from one other module**: add it to the module that needs it. Orders does this with `orders.customers`, a copy of the names and emails from Users.
- **Facts from several modules, owned by none of them**: add a module, here `reporting`. It subscribes to the others and nothing depends on it, so you can change or drop it freely.

Copy only the columns the report shows. Every copied column is data you also have to protect, and delete when a customer asks.

Create the module with the [`scaffold-module`](../.agents/skills/scaffold-module/SKILL.md) skill, including its inbox and outbox tables. It needs an outbox processor even though it publishes nothing, because that processor also deletes old inbox records. Add its name to the module list of the architecture tests, or they will not check it.

## 1. One row per order, filled in piece by piece

```sql
CREATE TABLE reporting.order_deliveries (
    order_id uuid PRIMARY KEY,
    shipping_country character varying(100),
    placed_at_utc timestamp with time zone,
    dispatched_at_utc timestamp with time zone,
    delivered_at_utc timestamp with time zone
);
```

Everything except the key is nullable. Events are not handled in the order they were raised, so "delivered" can arrive before "placed".

## 2. Subscribe to the facts

| Topic | Fills in |
| :--- | :--- |
| `order-placed` | `shipping_country`, `placed_at_utc` |
| `shipment-dispatched` | `dispatched_at_utc` |
| `shipment-delivered` | `delivered_at_utc` |

Each handler creates the row or updates its own columns, and never touches the others:

```sql
-- order-placed
INSERT INTO reporting.order_deliveries (order_id, shipping_country, placed_at_utc)
VALUES ($1, $2, $3)
ON CONFLICT (order_id) DO UPDATE
SET shipping_country = EXCLUDED.shipping_country, placed_at_utc = EXCLUDED.placed_at_utc;

-- shipment-dispatched passes NULL for $3, shipment-delivered passes NULL for $2
INSERT INTO reporting.order_deliveries AS d (order_id, dispatched_at_utc, delivered_at_utc)
VALUES ($1, $2, $3)
ON CONFLICT (order_id) DO UPDATE
SET dispatched_at_utc = COALESCE(EXCLUDED.dispatched_at_utc, d.dispatched_at_utc),
    delivered_at_utc = COALESCE(EXCLUDED.delivered_at_utc, d.delivered_at_utc);
```

These statements give the same row in any order and any number of times. That works because the facts never change once they have happened. For a value that does change, such as a name, store the time of the change beside it and ignore older events, as `orders.customers` does with `profile_updated_at_utc`.

Take times from the event, not from the clock of the handler. Where the event has a field for the time, such as `deliveredAtUtc`, prefer it to `occurredOnUtc`, which some runtimes set a moment after the time in the owner's row.

## 3. Copy what happened before the module existed

Subscriptions only see new events, and old ones cannot be replayed: processed events are deleted after `Outbox__RetentionDays` (7 by default). So each owning module offers a read-only page of its history in its `Contracts`:

```go
// OrdersPublicAPI lets another module copy the orders placed before it existed.
type OrdersPublicAPI interface {
	// ListPlacedOrders returns up to limit orders with an ID after the given one, in ID order.
	ListPlacedOrders(ctx context.Context, after uuid.UUID, limit int) ([]PlacedOrder, error)
}
```

Orders implements it against its own schema, and Shipments does the same for dispatched shipments:

```sql
SELECT id, shipping_country, created_at_utc
FROM orders.orders
WHERE id > $1
ORDER BY id
LIMIT $2;
```

The backfill walks the pages and writes each row with **the same statements as the event handlers**:

```go
for after := uuid.Nil; ; {
	page, err := h.orders.ListPlacedOrders(ctx, after, pageSize)
	if err != nil {
		return err
	}
	for _, o := range page {
		if err := h.db.RecordPlaced(ctx, o.OrderID, o.ShippingCountry, o.PlacedAtUTC); err != nil {
			return err
		}
		after = o.OrderID
	}
	if len(page) < pageSize {
		break
	}
}
```

Put it behind an endpoint that only administrators can call, such as `POST /api/reporting/backfill`. With a long history, run it as a background job so that it does not depend on one HTTP request.

**Deploy first, then run it.** The subscriptions must already be active, or events raised between the copy and the deploy are lost. In a rolling deploy, wait until the last old replica has stopped: with the in-memory bus, an old replica handles its own events and does not know the new module. You can run the backfill again at any time, also while orders come in.

## 4. Query the copy

```sql
SELECT shipping_country, COUNT(*) AS orders, COUNT(delivered_at_utc) AS delivered,
       AVG(delivered_at_utc - placed_at_utc) AS average_time
FROM reporting.order_deliveries
WHERE placed_at_utc IS NOT NULL
GROUP BY shipping_country
ORDER BY shipping_country;
```

The `WHERE` leaves out an order whose "placed" event is still on its way. The report runs slightly behind the other modules, so never use it to decide whether an order may be changed.

## Check it

Compare the copy with the source from a database console. This is the one place where a query across schemas is fine, because it is not part of the application. It lists the orders whose copy is missing or incomplete:

```sql
SELECT o.id
FROM orders.orders o
LEFT JOIN shipments.shipments s ON s.order_id = o.id
LEFT JOIN reporting.order_deliveries d ON d.order_id = o.id
WHERE d.placed_at_utc IS NULL
   OR d.shipping_country <> o.shipping_country
   OR (s.dispatched_at_utc IS NOT NULL AND d.dispatched_at_utc IS NULL)
   OR (s.delivered_at_utc IS NOT NULL AND d.delivered_at_utc IS NULL);
```

If it lists any, look for [failed events](./pluggable-event-bus.md) first, then run the backfill again. In your tests, cover "delivered" arriving before "placed", the same event twice, and a backfill over orders that already have rows.
