# In-Memory Event Bus: Topic Pub/Sub over Bounded Channels

This page covers the default `InMemory` transport in the .NET runtime. For both transports, the outbox and inbox rules, and RabbitMQ, see [pluggable-event-bus.md](./pluggable-event-bus.md). The other five runtimes implement the same design with their own bounded queue (see the table there).

## Why topic pub/sub instead of broadcast fan-out?

Naive in-memory buses either:
1. Push every event into a **single shared channel**, so one slow consumer stalls unrelated modules and retries are coupled across subscribers, or
2. **Broadcast** every event to every module's queue, wasting allocations, wakeups and inbox checks on events a module never subscribed to.

`InMemoryEventBus` (`runtimes/dotnet/src/Common/ModularMonolith.Common/EventBus`) sits behind `IEventBus` and routes each topic only to the subscriptions for it:

```mermaid
sequenceDiagram
    participant Cmd as Inventory reservation handler
    participant DB as PostgreSQL (inventory.outbox_messages)
    participant Outbox as ModuleOutboxProcessor<InventoryDbContext>
    participant Bus as InMemoryEventBus
    participant SubOrd as Channel: orders.order-stock-reserved
    participant SubShp as Channel: shipments.order-stock-reserved

    Cmd->>DB: Commit the reservation + outbox row (1 tx)
    Cmd--)Outbox: Pulse OutboxWakeupSignal on commit
    Outbox->>DB: Claim due rows (FOR UPDATE SKIP LOCKED)
    Outbox->>Bus: PublishAsync(OrderStockReservedIntegrationEvent)
    Note over Bus: Frozen lookup of the event type's subscriptions<br/>Users, Catalog and Inventory subscribe to nothing here: 0 writes
    Bus->>SubOrd: WriteAsync(delivery)
    Bus->>SubShp: WriteAsync(delivery)
    par Independent consumers
        SubOrd->>SubOrd: Claim inbox -> confirm the order
    and
        SubShp->>SubShp: Claim inbox -> create the pending shipment
    end
    Bus-->>Outbox: All subscriptions handled (or one dead-lettered)
    Outbox->>DB: Mark processed, or schedule a retry
```

## Key properties

- **Frozen topic routing**: `EventBusSubscriptions` builds a `FrozenDictionary<Type, ImmutableArray<EventBusSubscription>>` at startup. Publishing an event with no subscribers writes to no channel.
- **One bounded channel per subscription**: Each subscription (`<consumer_schema>.<topic>`, such as `inventory.order-placed`) has its own `Channel.CreateBounded<Delivery>` (`BoundedChannelFullMode.Wait`) read by `EventBus__ConsumerConcurrency` consumer loops (default `4`). A slow subscriber fills only its own channel, and the publisher waits instead of dropping events. Capacity is `EventBus__ChannelCapacity` (default `1024`).
- **Retries and dead letters per subscription**: `SubscriptionDispatcher` retries a failing handler up to `EventBus__MaxDeliveryAttempts` (default `3`), starting at `EventBus__InitialRetryDelayMs` (default `75`) and doubling. Only the failing subscription is retried. After the last attempt the delivery goes to the dead-letter list (`GET /api/system/event-bus/dead-letters`, replay with `POST /api/system/event-bus/dead-letters/{id}/replay`).
- **A failing subscription stops slowing the others**: retries make the publishing outbox worker wait, which costs all its other events time. When a subscription dead-letters `20 × EventBus__ConsumerConcurrency` deliveries in a row (80 by default, about 4.5 seconds under load), it gets one attempt per delivery until one succeeds. The outbox still retries each event later, the first time after 1 second, so the events of an outage are handled soon after it ends while the other modules carry on. A dead letter from a single attempt shows `attempts: 1`.
- **A slow subscription delays only its own events**: an outbox worker waits at most 1 second for a message. After that the message finishes on its own, under a 5-second lease that the process renews and gives back when it stops, and the worker goes on with the module's other events. See [Outbox: at-least-once publishing](./pluggable-event-bus.md#1-outbox-at-least-once-publishing) for the limits.
- **The outbox waits for delivery**: `PublishAsync` returns only after every subscription has handled the event. If one dead-letters, it throws, and the outbox row stays pending for a later attempt: after a quarter of the event's age, at least 1 second and at most `Outbox__RetryDelaySeconds`, until it reaches `Outbox__MaxAttempts`. Subscriptions that already succeeded skip the redelivery through their inbox.
- **Transactional outbox with wakeup**: `ModuleOutbox<TDbContext>` writes domain events and the W3C `trace_parent` in the same transaction as the aggregate change (through the request's `DbSession`) and pulses `OutboxWakeupSignal<TDbContext>` after commit. Each module runs `Outbox__Workers` workers (default `4`): a pulse wakes one idle worker, a full batch wakes one more, and one of them also polls every 2 seconds for crash recovery. A worker has up to `EventBus__ConsumerConcurrency` messages of its batch in flight and marks the whole batch processed in one statement. Events are not handled in the order they were raised, so handlers lock the aggregate and guard on its state.
- **Claim-first inbox**: `IdempotentIntegrationEventHandler` first runs `INSERT INTO <consumer_schema>.inbox_message_consumers ... ON CONFLICT DO NOTHING` inside the handler's transaction. A duplicate inserts nothing and skips.
- **Transport replaceability**: Modules depend only on `IEventBus` and `IntegrationEventHandler<T>`. Setting `EventBus__Transport=RabbitMq` swaps in `RabbitMqEventBus` with no module changes.
