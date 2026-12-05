# Custom `System.Threading.Channels` Topic Pub/Sub & Outbox/Inbox

## Why Topic Pub/Sub Instead of Broadcast Fan-Out?

Naive in-memory buses either:
1. Push every event into a **single shared channel** (causing head-of-line blocking where one slow consumer stalls unrelated modules, and coupling retry loops across subscribers), or
2. **Broadcast fan-out** every event to every module queue (wasting allocations, wakeups, and inbox checks on events a module never subscribed to).

`ModularMonolith.Common.EventBus` (`src/Common/ModularMonolith.Common/EventBus`) is kept in its own namespace behind `IEventBus` and implements **true broker-grade Topic -> Subscription routing**:

```mermaid
sequenceDiagram
    participant Cmd as Orders CommandHandler
    participant DB as PostgreSQL (orders.outbox_messages)
    participant Outbox as ModuleOutboxProcessor<OrdersDbContext>
    participant Router as ChannelEventBus (TopicSubscriptionRegistry)
    participant SubInv as Channel: inventory.order-cancelled
    participant SubShp as Channel: shipments.order-cancelled

    Cmd->>DB: Commit Order.Cancel + OutboxMessage (1 tx)
    Cmd--)Outbox: Pulse OutboxWakeupSignal (<1ms)
    Outbox->>DB: Read unprocessed outbox batch
    Outbox->>Router: PublishAsync(OrderCancelledIntegrationEvent)
    Note over Router: O(1) FrozenDictionary lookup on topic "order-cancelled"<br/>Users & Catalog are NOT touched (0 writes)
    Router->>SubInv: WriteAsync(envelope)
    Router->>SubShp: WriteAsync(envelope)
    par Independent Subscriber Scopes
        SubInv->>SubInv: Idempotent Inbox -> Release Stock
    and
        SubShp->>SubShp: Idempotent Inbox -> Cancel Pending Shipment
    end
```

## Key Engineering Properties

- **O(1) Lock-Free Routing**: `TopicSubscriptionRegistry` freezes a `FrozenDictionary<Type, ImmutableArray<SubscriptionChannel>>` mapping each `IIntegrationEvent` type exclusively to its subscribed channels. Publishing an event with zero subscribers performs zero channel writes.
- **Per-Subscription Bounded Channels**: Each subscription (`<consumer_schema>.<topic>`) owns a dedicated bounded `Channel<IntegrationEventEnvelope>` (`SingleReader = true`, `BoundedChannelFullMode.Wait` backpressure) and its own consumer loop in `ChannelSubscriptionHostedService`.
- **Isolated Retries & Dead-Letter Replay**: If one subscriber fails, exponential backoff retries (`MaxDeliveryAttempts`) and dead-lettering (`ReplayDeadLetterAsync`) apply **only** to that failing subscription—sibling subscribers on the same topic are never re-invoked or delayed.
- **Transactional Outbox + Instant Signal Wakeup**: `InsertOutboxMessagesInterceptor` persists domain events in the same PostgreSQL transaction as aggregate mutations and pulses `OutboxWakeupSignal<TDbContext>` on commit, giving sub-10ms happy-path latency while retaining periodic fallback polling for crash recovery.
- **Transactional Idempotent Inbox**: `IdempotentIntegrationEventHandler` records `(InboxMessageId, ConsumerName)` inside `<consumer_schema>.inbox_message_consumers` in the same database transaction as the handler's side effects.
- **Broker Replaceability**: Because modules depend only on `IEventBus` and `IntegrationEventHandler<T>` in the `ModularMonolith.Common.EventBus` namespace, replacing the channel broker with RabbitMQ, Azure Service Bus, or Kafka when extracting a microservice is a single composition-root change.
