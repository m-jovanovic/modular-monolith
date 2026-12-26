# Event Bus — In-Memory Bounded Channels or RabbitMQ

Modules never depend on a transport. Every bounded context publishes integration events through the common `IEventBus` seam, fed by its own transactional outbox, and consumes them idempotently through its own inbox. Every runtime ships two implementations of that seam and picks one at startup from `EventBus__Transport`:

| `EventBus__Transport` | Implementation | When to use it |
| :--- | :--- | :--- |
| `InMemory` *(default)* | Per-subscription bounded channels inside the process | One process, no extra infrastructure. |
| `RabbitMq` | Durable topic exchange + one durable queue per subscription | Several replicas, or a module that runs [in its own service](./service-extraction-gateway.md). |

Any other value fails fast at startup. `GET /api/system/architecture` reports the active transport as `in-memory` or `rabbitmq`.

```
Domain aggregate raises a domain event
  └─> <schema>.outbox_messages            (same transaction as the aggregate, W3C trace_parent stored)
        └─> outbox worker                 (claims rows with FOR UPDATE SKIP LOCKED, retries with backoff)
              └─> IEventBus.Publish(<topic>)
                    ├─ InMemory: O(1) topic → subscriptions lookup, one bounded channel per subscription
                    └─ RabbitMq: topic exchange "integration-events", routing key = topic, publisher confirms
                          └─> subscription handler    (bounded in-process retries, then dead letter)
                                └─> <schema>.inbox_message_consumers   (claim-first INSERT … ON CONFLICT DO NOTHING)
```

---

## 1. Outbox: at-least-once publishing

- Rows are claimed with `SELECT … FOR UPDATE SKIP LOCKED` inside a transaction, so any number of workers or replicas can poll the same schema without double-publishing a row.
- Only rows with `attempt_count < Outbox__MaxAttempts` (default `10`) and `next_attempt_on_utc` due are claimed. The next attempt after a failure waits a quarter of the message's age, at least 1 second and at most `Outbox__RetryDelaySeconds` (default `30`). An event of a short outage is therefore handled soon after it. The quick retries raise `attempt_count` only once per `Outbox__RetryDelaySeconds` of the message's age, so a failing message is still parked after about 5 minutes. A row that reaches the limit stays in the table, unprocessed, until someone [retries it](#5-recovering-failed-events).
- Only versioned wire types (`<Event>.v1`) are dispatched. An unknown or unversioned type is parked the same way instead of crashing the worker.
- Each module runs `Outbox__Workers` workers per process (default `4`). A commit wakes one idle worker, a worker that claims a full batch of 25 wakes one more, and one worker per module also polls every 2 seconds, so idle workers add no database load. Each worker starts the messages of its batch in claim order, with at most `EventBus__ConsumerConcurrency` of them in flight, so one slow handler does not hold up the rest of the batch.
- A worker waits at most 1 second for a message. A slower one finishes on its own and is marked processed then, while the worker goes on, so a slow or stuck subscriber delays its own events and not the module's other ones. Its row stays unprocessed and is leased: `next_attempt_on_utc` is 5 seconds ahead, and one statement per module renews it every second. A process that stops normally gives its leases back, so the next one dispatches the messages at once. If the process dies, they are dispatched again when the lease ends, within about 7 seconds. A process that can't renew its leases, because it is paused or can't reach the database, may see another process dispatch the same message, and the inbox makes sure that each subscriber handles it once. A process never dispatches a message again that it still handles itself. Up to 1,000 messages per module can be in this state in one process. At that limit the workers wait again.
- There is no time limit for a handler. A call to another system needs its own timeout: a handler that never returns keeps one of the subscription's consumers until the process restarts, and four of them stop that subscription. The log then has the warning "outbox message is slow", and `pendingMessages` of the subscription grows in `GET /api/system/architecture`.
- What a batch did is written once, at the end: one statement records every handler that ran in `<schema>.outbox_message_consumers` and marks every successful message processed. A failed message only gets its own retry scheduled. If the process dies before that commit, the batch is dispatched again and the inbox skips what was already handled.
- A worker holds its connection for the whole batch while the handlers it waits for need connections of their own, so the effective number is `min(Outbox__Workers, max(1, floor(poolMax / (2 × modules))))`. With the default pool of 64 connections and 5 modules that allows 6. A TypeScript or Python worker process (`Server__Workers` > 1) has a share of the pool and gets fewer, down to 1. The runtime logs the effective number at startup when it differs.

## 2. Inbox: exactly-once handling per subscription

The handler's transaction first runs `INSERT INTO <schema>.inbox_message_consumers (inbox_message_id, name) VALUES (…) ON CONFLICT DO NOTHING` (and records the event in `<schema>.inbox_messages` in the same statement), then the handler's own writes, then commits.

- The primary key is the lock. A concurrent duplicate blocks on that key until the first transaction finishes.
- If the first commits, the duplicate inserts nothing and skips. If it rolls back, the duplicate claims the message and runs.
- There is no read-then-write race and no advisory lock, and it works the same for both transports. A redelivery from RabbitMQ after a crash between commit and ack is absorbed here.

### Ordering

Each subscription handles up to `EventBus__ConsumerConcurrency` deliveries at the same time (default `4`), on both transports. Together with several outbox workers this means events are **not** handled in the order they were raised, not even inside one process. That is the same guarantee several replicas give, and handlers are written for it: they take the aggregate's row lock or the per-order advisory lock, guard on the aggregate's state, and keep a tombstone for "cancelled before it existed" (`inventory.cancelled_orders`, `shipments.cancelled_orders`).

The projections that used to depend on order are written for it too:

- **Order status.** `shipment-fulfilment-started` and `shipment-delivered` also apply to an order that is still `PendingStock`, and a `shipment-dispatched` that arrives after `shipment-delivered` keeps the order `Delivered` and only adds the carrier and tracking code.
- **Discontinued stock.** `product-discontinued` always records a tombstone in `inventory.discontinued_products`, and `product-published` provisions the stock item already discontinued when the tombstone is there. Both run under a per-product advisory lock, so they see each other whichever commits first.
- **Customer names in Orders.** `user-registered` and `user-profile-updated` run the same upsert, which only replaces a profile with one whose event is not older (`orders.customers.profile_updated_at_utc`). The profile-updated event carries the email, so it can create the customer when it is handled first. Event timestamps come from the host clock, taken under the user's row lock.

Set `Outbox__Workers=1` and `EventBus__ConsumerConcurrency=1` to handle every module's events strictly in order inside one process, at the cost of a saga that processes one event at a time and waits for a slow handler.

## 3. In-memory transport

Every runtime uses the same O(1) frozen topic → subscription table with one bounded channel per subscription, so a slow subscriber never blocks its siblings:

| Runtime | Bounded channel primitive |
| :--- | :--- |
| `.NET 11` | `System.Threading.Channels.Channel.CreateBounded<T>` |
| `Rust` | `tokio::sync::mpsc::channel(capacity)` |
| `Go 1.27` | `make(chan envelope, capacity)` |
| `TypeScript` (Node 26) | `BoundedAsyncChannel<Envelope>(capacity)` |
| `Python 3.15` | `asyncio.Queue(maxsize=capacity)` |
| `Java 27` | `LinkedBlockingQueue<Envelope>(capacity)` on virtual threads |
| `Kotlin 2.5` | `Channel<Envelope>(capacity)` read by coroutines |

Each channel is read by `EventBus__ConsumerConcurrency` consumers, and a publish still completes only after every subscriber handled that event. The outbox does not wait longer than 1 second for it, see [section 1](#1-outbox-at-least-once-publishing).

Settings: `EventBus__ChannelCapacity` (default `1024`), `EventBus__ConsumerConcurrency` (default `4`), `EventBus__MaxDeliveryAttempts` (default `3`), `EventBus__InitialRetryDelayMs` (default `75`, doubled per attempt). A subscription that dead-lettered `20 × EventBus__ConsumerConcurrency` deliveries in a row gets one attempt per delivery until one succeeds, so it does not hold up the outbox for the other modules. A delivery that exhausts its attempts goes to the dead-letter list at `GET /api/system/event-bus/dead-letters` (`system:read`) and can be replayed with `POST /api/system/event-bus/dead-letters/{id}/replay` (`system:manage`).

## 4. RabbitMQ transport

The topology is identical in every runtime, so a module extracted into a separate process in another language keeps consuming the same queues:

| Concept | RabbitMQ object |
| :--- | :--- |
| Topic (`order-placed`) | Routing key on the durable topic exchange `integration-events` |
| Subscription (`inventory.order-placed`) | Durable queue of the same name, bound to its topic |
| Dead letter | Queue `<subscription>.dead-letter`, bound to the direct exchange `integration-events.dead-letter` |
| Message | camelCase JSON body, `message_id` = event id, `type` = topic, persistent, `traceparent` header |

- The outbox waits for a publisher confirm. If the application has subscribers for a topic and RabbitMQ routes the message to zero queues, the publish fails and the row stays eligible for retry. This check cannot detect one missing binding when another queue still accepts the message. Topics with no registered subscribers can still be published.
- Redrive requires a route to the subscription's own queue. If that queue disappears during the move, the broker returns the copy and the original stays in the dead-letter queue.
- Consumers run with prefetch `EventBus__ConsumerConcurrency` (default `4`), handle that many deliveries of a queue at the same time and ack each one only after its inbox transaction commits. After `EventBus__MaxDeliveryAttempts` failed in-process attempts the message is rejected into its dead-letter queue.
- The process also records each dead letter in the same list as the in-memory bus, so `GET /api/system/event-bus/dead-letters` and the replay endpoint work for both transports. A replay runs the subscription handler again (through the inbox, so it stays idempotent). The message also stays in its RabbitMQ dead-letter queue until someone [moves it back](#5-recovering-failed-events).

Settings: `EventBus__RabbitMq__ConnectionString` (default `amqp://guest:guest@localhost:5672/`, an empty vhost means `/`).

### Running it locally

```sh
cp .env.example .env
# in .env: EVENTBUS_TRANSPORT=RabbitMq
docker compose --profile rabbitmq up -d --build
```

The `rabbitmq` profile starts `rabbitmq:4.4-management-alpine` (management UI on `http://localhost:15672`, `guest` / `guest`), and the API waits for it to be healthy. Without the profile the API starts without it, which is what the `InMemory` default wants.

Projects generated with `npx create-modular-monolith --event-bus rabbitmq` get the broker in their Compose file and CI workflow from the start.

### Testing both transports

The conformance suite runs against either transport:

```sh
APP_CONFORMANCE_RUNTIMES=go APP_CONFORMANCE_EVENT_BUS=rabbitmq dotnet test tests/ModularMonolith.ConformanceTests
```

Each runtime's integration tests use `APP_TEST_EVENT_BUS=rabbitmq` and `APP_TEST_RABBITMQ_URL` to run against a broker.

## 5. Recovering failed events

Fix the cause first, then retry. Every handler runs through its inbox, so a retry never repeats work that already succeeded, unless the inbox record is older than `Outbox__RetentionDays`. The console's **System diagnostics** page has a button for each of these.

| What you see | Where the event is | How to retry it |
| :--- | :--- | :--- |
| A message in `GET /api/system/outbox/failed` | The publishing module's `outbox_messages` table. One with `isParked: true` used up its attempts and is not tried again. | `POST /api/system/outbox/{module}/{id}/retry` |
| `deadLetterQueueMessages` above zero for a subscription in `GET /api/system/architecture` (RabbitMQ only) | The queue `<subscription>.dead-letter` | `POST /api/system/event-bus/subscriptions/{name}/redrive` moves every message there back to its queue |
| An entry in `GET /api/system/event-bus/dead-letters` | The memory of the process that failed, so a restart clears it | `POST /api/system/event-bus/dead-letters/{id}/replay` runs the handler now and returns `409` with the error if it fails again |

The first two survive a restart. The third is the quickest way to see an error and test a fix. Reading needs `system:read`, retrying needs `system:manage`.

Alert on the `outbox.parked` and `eventbus.dead_lettered` counters: an increase means an event is waiting for someone.

## 6. Adding another broker

Kafka, Azure Service Bus, NATS or SNS/SQS fit the same seam: implement `IEventBus` next to the RabbitMQ implementation in your runtime's common event bus package and reuse its subscription dispatcher, which already handles retries, dead letters, metrics and trace propagation. Map topics and subscriptions the same way:

| Concept | Kafka | Azure Service Bus | SNS + SQS | NATS JetStream |
| :--- | :--- | :--- | :--- | :--- |
| Topic `order-placed` | Topic `order-placed` | Topic `order-placed` | SNS topic | Subject `integration-events.order-placed` |
| Subscription `inventory.order-placed` | Consumer group | Topic subscription | Dedicated SQS queue | Durable consumer |

The outbox and inbox stay unchanged whatever the broker.
