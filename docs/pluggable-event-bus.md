# Pluggable Event Bus — From In-Memory Bounded Channels to External Message Brokers

The app's modules **never** depend on a transport technology. Every bounded context publishes integration events exclusively through `ModularMonolith.Common.EventBus.IEventBus` (persisted atomically via `<schema>.outbox_messages`) and consumes events idempotently via `<schema>.inbox_message_consumers`.

Underneath `IEventBus`, **`ModularMonolith.Common.EventBus` exposes a pluggable `IEventBusTransport` seam**:

```
Domain Aggregate (IDomainEvent)
  └─> <schema>.outbox_messages (atomic SQL transaction + W3C trace_parent)
        └─> Outbox Worker -> IEventBus.PublishAsync(event)
              └─> IEventBusTransport (PLUGGABLE SEAM)
                    ├─ Default ("Channels"): InMemoryChannelEventBusTransport (<10µs, zero JSON serialization)
                    ├─ Built-in ("WireBroker"): InMemoryWireBrokerTransport (UTF-8 JSON + remote W3C traceparent simulator)
                    └─ Custom Broker: WireBrokerEventBusTransportBase -> RabbitMQ / Kafka / Azure Service Bus / NATS
                          └─> IdempotentIntegrationEventHandler -> <schema>.inbox_message_consumers
```

---

## 1. Bounded Channels Across All 6 Polyglot Runtimes

Every runtime implements the exact same **O(1) frozen topic routing table + per-subscription bounded channel** architecture so slow or failing subscribers never cause head-of-line blocking for sibling modules:

| Runtime | Bounded Channel Primitive | Execution Model | Pluggable Seam |
| :--- | :--- | :--- | :--- |
| **`.NET 11` (C# 15)** | `System.Threading.Channels.Channel.CreateBounded<T>` | Async `ValueTask` state machine (`SingleReader = true`) | `IEventBusTransport` / `WireBrokerEventBusTransportBase` |
| **`Go 1.24`** | Native language primitive `make(chan Envelope, capacity)` | Lightweight Go scheduler goroutines | `application.EventBus` (`internal/common/application`) |
| **`Rust`** | `tokio::sync::mpsc::channel::<Envelope>(capacity)` | Tokio work-stealing async tasks + compile-time drop closure | `modular_monolith_common_application::EventBus` trait |
| **`Java 21 LTS`** | `LinkedBlockingQueue<Envelope>(capacity)` | Project Loom **Virtual Threads** (unmounts carrier thread on `.put()`/`.take()`) | `io.modularmonolith.common.application.IEventBus` |
| **`Python 3.13`** | `asyncio.Queue(maxsize=capacity)` | Coroutine backpressure on the `asyncio` event loop | `modular_monolith.common.application.EventBus` protocol |
| **`TypeScript 5.8`** | `BoundedAsyncChannel<Envelope>(capacity)` | Zero-dependency Promise ring queue with `AsyncIterable` consumers | `IEventBus` (`src/common/application/event-bus.ts`) |

---

## 2. Switching Transports via Configuration (Zero Code Changes)

Out of the box, the app supports two built-in transports via `EventBus:Transport` (or `EventBus__Transport` in `.env` / `docker-compose.yml`):

- **`Channels` (Default)**: Zero-serialization `InMemoryChannelEventBusTransport` using `System.Threading.Channels` inside a single modular monolith process.
- **`WireBroker`**: `InMemoryWireBrokerTransport`—forces every integration event through full `System.Text.Json` UTF-8 byte serialization and remote W3C `00-<traceId>-<spanId>-<flags>` `traceparent` header reconstruction. Enable this in staging/CI before extracting a module to verify 100% wire serializability without needing a broker container.

```sh
# Test wire serialization & remote W3C trace propagation locally:
EVENTBUS_TRANSPORT=WireBroker docker compose up -d
```

---

## 3. Plugging In an External Broker (RabbitMQ, Kafka, Azure Service Bus, NATS)

When you scale horizontally across multiple replicas or extract a module (e.g., `Inventory`) behind the edge reverse proxy gateway, subclass **`WireBrokerEventBusTransportBase`**.

`ModularMonolith.Common.EventBus` **automatically handles**:
- `System.Text.Json` UTF-8 serialization & typed deserialization (`EventBusWireEnvelope.PayloadUtf8Json`)
- W3C `traceparent` / `tracestate` extraction & distributed consumer span parenting (`ActivityKind.Consumer`)
- OpenTelemetry metrics (`modular_monolith.eventbus.published`, `delivered`, `retried`, `dead_lettered`)
- Exponential-backoff retries & dead-letter queue replay (`/api/system/event-bus/dead-letters/{id}/replay`)
- Transactional Outbox publishing + Transactional Inbox consumer deduplication (`<schema>.inbox_message_consumers`)

You only implement **two methods**: `PublishWireAsync` and `ConsumeWireAsync`.

### Example: RabbitMQ Topic Exchange Transport (`RabbitMQ.Client` v7)

```csharp
using System.Text;
using ModularMonolith.Common.EventBus;
using RabbitMQ.Client;
using RabbitMQ.Client.Events;

public sealed class RabbitMqEventBusTransport(IConnection connection) : WireBrokerEventBusTransportBase
{
    private const string ExchangeName = "modular-monolith.events";

    public override string Name => "rabbitmq";
    public override string DisplayDescription => "RabbitMQ Topic Exchange + Transactional Outbox/Inbox";

    protected override async ValueTask PublishWireAsync(
        EventBusWireEnvelope envelope,
        IReadOnlyList<TopicSubscriptionDescriptor> matchingSubscriptions,
        CancellationToken cancellationToken)
    {
        await using IChannel channel = await connection.CreateChannelAsync(cancellationToken: cancellationToken);
        await channel.ExchangeDeclareAsync(ExchangeName, ExchangeType.Topic, durable: true, cancellationToken: cancellationToken);

        BasicProperties props = new()
        {
            MessageId = envelope.MessageId.ToString(),
            Type = envelope.EventTypeFullName,
            ContentType = "application/json",
            DeliveryMode = DeliveryModes.Persistent,
            Headers = new Dictionary<string, object?>
            {
                ["traceparent"] = envelope.TraceParent,
                ["tracestate"] = envelope.TraceState
            }
        };

        await channel.BasicPublishAsync(
            exchange: ExchangeName,
            routingKey: envelope.TopicName, // e.g. "order-placed"
            mandatory: false,
            basicProperties: props,
            body: envelope.PayloadUtf8Json,
            cancellationToken: cancellationToken);
    }

    protected override async Task ConsumeWireAsync(
        IReadOnlyList<TopicSubscriptionDescriptor> subscriptions,
        Func<string, EventBusWireEnvelope, CancellationToken, Task> onWireMessageReceived,
        CancellationToken stoppingToken)
    {
        IChannel channel = await connection.CreateChannelAsync(cancellationToken: stoppingToken);
        await channel.ExchangeDeclareAsync(ExchangeName, ExchangeType.Topic, durable: true, cancellationToken: stoppingToken);
        await channel.BasicQosAsync(prefetchSize: 0, prefetchCount: 16, global: false, cancellationToken: stoppingToken);

        foreach (TopicSubscriptionDescriptor sub in subscriptions)
        {
            // Durable queue per module subscription (e.g. "inventory.order-placed", "shipments.order-cancelled")
            await channel.QueueDeclareAsync(sub.SubscriptionName, durable: true, exclusive: false, autoDelete: false, cancellationToken: stoppingToken);
            await channel.QueueBindAsync(sub.SubscriptionName, ExchangeName, routingKey: sub.TopicName, cancellationToken: stoppingToken);

            AsyncEventingBasicConsumer consumer = new(channel);
            string subName = sub.SubscriptionName;
            string topicName = sub.TopicName;

            consumer.ReceivedAsync += async (_, ea) =>
            {
                string? traceParent = TryReadHeader(ea.BasicProperties.Headers, "traceparent");
                string? traceState = TryReadHeader(ea.BasicProperties.Headers, "tracestate");

                EventBusWireEnvelope wire = new(
                    Guid.TryParse(ea.BasicProperties.MessageId, out Guid id) ? id : Guid.NewGuid(),
                    topicName,
                    ea.BasicProperties.Type ?? string.Empty,
                    ea.Body.ToArray(),
                    traceParent,
                    traceState,
                    DateTime.UtcNow);

                await onWireMessageReceived(subName, wire, stoppingToken);
                await channel.BasicAckAsync(ea.DeliveryTag, multiple: false, stoppingToken);
            };

            await channel.BasicConsumeAsync(subName, autoAck: false, consumer: consumer, cancellationToken: stoppingToken);
        }

        await Task.Delay(Timeout.Infinite, stoppingToken);
    }

    private static string? TryReadHeader(IDictionary<string, object?>? headers, string key) =>
        headers is not null && headers.TryGetValue(key, out object? raw) && raw is byte[] bytes
            ? Encoding.UTF8.GetString(bytes)
            : null;
}
```

### Registering Your Custom Transport in `Program.cs` (1 Line)

In `src/Api/Program.cs` (or in an extracted microservice's host), replace or override the transport registration:

```csharp
builder.Services.AddAppEventBus<RabbitMqEventBusTransport>(builder.Configuration);
```

### Broker Mapping Cheat Sheet

| Concept in this app | RabbitMQ | Apache Kafka | Azure Service Bus | AWS SNS + SQS | NATS JetStream |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`TopicName`** (`order-placed`) | Routing key on `modular-monolith.events` Topic Exchange | Topic `modular_monolith.order-placed` | Topic `order-placed` | SNS Topic `modular-monolith-order-placed` | Subject `modular-monolith.events.order-placed` |
| **`SubscriptionName`** (`inventory.order-placed`) | Durable Queue bound to `order-placed` | Consumer Group `inventory.order-placed` | Topic Subscription `inventory` | Dedicated SQS Queue `inventory-order-placed` | Durable Consumer `inventory_order_placed` |
| **At-Least-Once Producer** | `<schema>.outbox_messages` | `<schema>.outbox_messages` | `<schema>.outbox_messages` | `<schema>.outbox_messages` | `<schema>.outbox_messages` |
| **Idempotent Consumer** | `<schema>.inbox_message_consumers` | `<schema>.inbox_message_consumers` | `<schema>.inbox_message_consumers` | `<schema>.inbox_message_consumers` | `<schema>.inbox_message_consumers` |
