using System.Collections.Concurrent;
using System.Collections.Frozen;
using System.Collections.Immutable;
using System.Diagnostics;
using System.Threading.Channels;
using Microsoft.Extensions.Options;
using Orbit.Common.Application.EventBus;

namespace Orbit.Common.EventBus;

/// <summary>
/// Broker-agnostic wire representation of an <see cref="IIntegrationEvent"/> for external message brokers
/// (RabbitMQ, Apache Kafka, Azure Service Bus, AWS SNS/SQS, NATS JetStream, Redis Streams).
/// </summary>
public sealed record EventBusWireEnvelope(
    Guid MessageId,
    string TopicName,
    string EventTypeFullName,
    ReadOnlyMemory<byte> PayloadUtf8Json,
    string? TraceParent,
    string? TraceState,
    DateTime PublishedAtUtc)
{
    internal DeliveryReceipt? Receipt { get; init; }
}

internal sealed class DeliveryReceipt
{
    private readonly TaskCompletionSource<bool> _completion = new(TaskCreationOptions.RunContinuationsAsynchronously);

    public void Complete(bool delivered) => _completion.TrySetResult(delivered);

    public async Task WaitAsync(CancellationToken cancellationToken)
    {
        if (!await _completion.Task.WaitAsync(cancellationToken))
        {
            throw new InvalidOperationException("Subscriber delivery failed. The outbox message remains pending.");
        }
    }
}

public sealed record TopicSubscriptionDescriptor(
    Type EventType,
    string TopicName,
    string SubscriptionName,
    Type HandlerType);

public sealed record EventBusDeliveryPacket(
    Guid MessageId,
    IIntegrationEvent? InMemoryEvent,
    EventBusWireEnvelope? WireEnvelope,
    ActivityContext? ProducerContext,
    DateTime PublishedAtUtc)
{
    internal DeliveryReceipt? Receipt { get; init; }
}

/// <summary>
/// Pluggable transport seam beneath <see cref="IEventBus"/>.
/// Swap in-memory <see cref="System.Threading.Channels"/> for any external broker via
/// <c>services.AddOrbitEventBus&lt;TTransport&gt;(configuration)</c> without modifying any module code.
/// </summary>
public interface IEventBusTransport
{
    string Name { get; }

    string DisplayDescription { get; }

    int GetPendingCount(string subscriptionName);

    ValueTask PublishAsync(
        string topicName,
        IReadOnlyList<TopicSubscriptionDescriptor> matchingSubscriptions,
        Func<EventBusWireEnvelope> wireEnvelopeFactory,
        IIntegrationEvent inMemoryEvent,
        ActivityContext? producerContext,
        CancellationToken cancellationToken = default);

    ValueTask ReplayAsync(
        TopicSubscriptionDescriptor subscription,
        EventBusDeliveryPacket packet,
        CancellationToken cancellationToken = default);

    Task RunConsumersAsync(
        IReadOnlyList<TopicSubscriptionDescriptor> subscriptions,
        Func<TopicSubscriptionDescriptor, EventBusDeliveryPacket, CancellationToken, Task> deliverAsync,
        CancellationToken stoppingToken);
}

/// <summary>
/// Base class for external message broker transports (RabbitMQ, Kafka, Azure Service Bus, AWS SNS/SQS, NATS).
/// Implementers only override <see cref="PublishWireAsync"/> and <see cref="ConsumeWireAsync"/>; JSON serialization,
/// W3C <c>traceparent</c> propagation, retries, OpenTelemetry spans, and dead-letter replay are handled automatically.
/// </summary>
public abstract class WireBrokerEventBusTransportBase : IEventBusTransport
{
    public abstract string Name { get; }

    public abstract string DisplayDescription { get; }

    public virtual int GetPendingCount(string subscriptionName) => 0;

    public async ValueTask PublishAsync(
        string topicName,
        IReadOnlyList<TopicSubscriptionDescriptor> matchingSubscriptions,
        Func<EventBusWireEnvelope> wireEnvelopeFactory,
        IIntegrationEvent inMemoryEvent,
        ActivityContext? producerContext,
        CancellationToken cancellationToken = default)
    {
        EventBusWireEnvelope envelope = wireEnvelopeFactory();
        await PublishWireAsync(envelope, matchingSubscriptions, cancellationToken);
    }

    public virtual async ValueTask ReplayAsync(
        TopicSubscriptionDescriptor subscription,
        EventBusDeliveryPacket packet,
        CancellationToken cancellationToken = default)
    {
        if (packet.WireEnvelope is null)
        {
            throw new InvalidOperationException("Cannot replay a wire-broker dead-letter without a serialized wire envelope.");
        }

        await ReplayWireToSubscriptionAsync(subscription, packet.WireEnvelope, cancellationToken);
    }

    public Task RunConsumersAsync(
        IReadOnlyList<TopicSubscriptionDescriptor> subscriptions,
        Func<TopicSubscriptionDescriptor, EventBusDeliveryPacket, CancellationToken, Task> deliverAsync,
        CancellationToken stoppingToken)
    {
        Dictionary<string, TopicSubscriptionDescriptor> bySubscription =
            subscriptions.ToDictionary(s => s.SubscriptionName, StringComparer.OrdinalIgnoreCase);

        return ConsumeWireAsync(
            subscriptions,
            async (subscriptionName, wireEnvelope, ct) =>
            {
                if (!bySubscription.TryGetValue(subscriptionName, out TopicSubscriptionDescriptor? descriptor))
                {
                    return;
                }

                ActivityContext? parentContext = null;
                if (!string.IsNullOrWhiteSpace(wireEnvelope.TraceParent) &&
                    ActivityContext.TryParse(wireEnvelope.TraceParent, wireEnvelope.TraceState, isRemote: true, out ActivityContext parsed))
                {
                    parentContext = parsed;
                }

                EventBusDeliveryPacket packet = new(
                    wireEnvelope.MessageId,
                    InMemoryEvent: null,
                    WireEnvelope: wireEnvelope,
                    ProducerContext: parentContext,
                    PublishedAtUtc: wireEnvelope.PublishedAtUtc) { Receipt = wireEnvelope.Receipt };

                await deliverAsync(descriptor, packet, ct);
            },
            stoppingToken);
    }

    protected abstract ValueTask PublishWireAsync(
        EventBusWireEnvelope envelope,
        IReadOnlyList<TopicSubscriptionDescriptor> matchingSubscriptions,
        CancellationToken cancellationToken);

    protected virtual ValueTask ReplayWireToSubscriptionAsync(
        TopicSubscriptionDescriptor subscription,
        EventBusWireEnvelope envelope,
        CancellationToken cancellationToken) =>
        PublishWireAsync(envelope, [subscription], cancellationToken);

    protected abstract Task ConsumeWireAsync(
        IReadOnlyList<TopicSubscriptionDescriptor> subscriptions,
        Func<string, EventBusWireEnvelope, CancellationToken, Task> onWireMessageReceived,
        CancellationToken stoppingToken);
}

/// <summary>
/// Default high-throughput in-process transport backed by dedicated bounded <see cref="System.Threading.Channels.Channel{T}"/>
/// queues per <c>(topic, subscription)</c> with zero JSON serialization overhead.
/// </summary>
public sealed class InMemoryChannelEventBusTransport(IOptions<EventBusOptions> options) : IEventBusTransport
{
    private readonly int _capacity = Math.Max(16, options.Value.ChannelCapacity);
    private readonly Lock _sync = new();
    private FrozenDictionary<string, Channel<EventBusDeliveryPacket>>? _channelsBySubscription;

    public string Name => "orbit.channels";

    public string DisplayDescription => "System.Threading.Channels Topic Pub/Sub + Transactional Outbox/Inbox";

    public int GetPendingCount(string subscriptionName)
    {
        FrozenDictionary<string, Channel<EventBusDeliveryPacket>>? map = Volatile.Read(ref _channelsBySubscription);
        if (map is not null && map.TryGetValue(subscriptionName, out Channel<EventBusDeliveryPacket>? channel))
        {
            return channel.Reader.CanCount ? channel.Reader.Count : 0;
        }

        return 0;
    }

    public async ValueTask PublishAsync(
        string topicName,
        IReadOnlyList<TopicSubscriptionDescriptor> matchingSubscriptions,
        Func<EventBusWireEnvelope> wireEnvelopeFactory,
        IIntegrationEvent inMemoryEvent,
        ActivityContext? producerContext,
        CancellationToken cancellationToken = default)
    {
        if (matchingSubscriptions.Count == 0)
        {
            return;
        }

        FrozenDictionary<string, Channel<EventBusDeliveryPacket>> map = EnsureChannels(matchingSubscriptions);
        EventBusDeliveryPacket packet = new(
            inMemoryEvent.Id,
            InMemoryEvent: inMemoryEvent,
            WireEnvelope: null,
            ProducerContext: producerContext,
            PublishedAtUtc: DateTime.UtcNow);

        List<DeliveryReceipt> receipts = [];
        foreach (TopicSubscriptionDescriptor sub in matchingSubscriptions)
        {
            DeliveryReceipt receipt = new();
            receipts.Add(receipt);
            await map[sub.SubscriptionName].Writer.WriteAsync(packet with { Receipt = receipt }, cancellationToken);
        }

        await Task.WhenAll(receipts.Select(receipt => receipt.WaitAsync(cancellationToken)));
    }

    public async ValueTask ReplayAsync(
        TopicSubscriptionDescriptor subscription,
        EventBusDeliveryPacket packet,
        CancellationToken cancellationToken = default)
    {
        FrozenDictionary<string, Channel<EventBusDeliveryPacket>> map = EnsureChannels([subscription]);
        if (map.TryGetValue(subscription.SubscriptionName, out Channel<EventBusDeliveryPacket>? ch))
        {
            await ch.Writer.WriteAsync(packet, cancellationToken);
        }
    }

    public async Task RunConsumersAsync(
        IReadOnlyList<TopicSubscriptionDescriptor> subscriptions,
        Func<TopicSubscriptionDescriptor, EventBusDeliveryPacket, CancellationToken, Task> deliverAsync,
        CancellationToken stoppingToken)
    {
        FrozenDictionary<string, Channel<EventBusDeliveryPacket>> map = EnsureChannels(subscriptions);

        Task[] loops = subscriptions
            .Select(async sub =>
            {
                Channel<EventBusDeliveryPacket> ch = map[sub.SubscriptionName];
                await foreach (EventBusDeliveryPacket packet in ch.Reader.ReadAllAsync(stoppingToken))
                {
                    await deliverAsync(sub, packet, stoppingToken);
                }
            })
            .ToArray();

        await Task.WhenAll(loops);
    }

    private FrozenDictionary<string, Channel<EventBusDeliveryPacket>> EnsureChannels(
        IReadOnlyList<TopicSubscriptionDescriptor> seedSubscriptions)
    {
        FrozenDictionary<string, Channel<EventBusDeliveryPacket>>? existing = Volatile.Read(ref _channelsBySubscription);
        if (existing is not null && seedSubscriptions.All(s => existing.ContainsKey(s.SubscriptionName)))
        {
            return existing;
        }

        lock (_sync)
        {
            Dictionary<string, Channel<EventBusDeliveryPacket>> builder = _channelsBySubscription is not null
                ? new Dictionary<string, Channel<EventBusDeliveryPacket>>(_channelsBySubscription, StringComparer.OrdinalIgnoreCase)
                : new Dictionary<string, Channel<EventBusDeliveryPacket>>(StringComparer.OrdinalIgnoreCase);

            foreach (TopicSubscriptionDescriptor sub in seedSubscriptions)
            {
                if (!builder.ContainsKey(sub.SubscriptionName))
                {
                    builder[sub.SubscriptionName] = Channel.CreateBounded<EventBusDeliveryPacket>(
                        new BoundedChannelOptions(_capacity)
                        {
                            FullMode = BoundedChannelFullMode.Wait,
                            SingleReader = true,
                            SingleWriter = false,
                            AllowSynchronousContinuations = false
                        });
                }
            }

            FrozenDictionary<string, Channel<EventBusDeliveryPacket>> frozen =
                builder.ToFrozenDictionary(StringComparer.OrdinalIgnoreCase);
            Volatile.Write(ref _channelsBySubscription, frozen);
            return frozen;
        }
    }
}

/// <summary>
/// Built-in wire-serializing broker simulator (<c>EventBus:Transport=WireBroker</c>) that forces full UTF-8 JSON
/// serialization and remote W3C <c>traceparent</c> propagation across isolated consumer queues—proving external broker
/// readiness in CI without spinning up RabbitMQ or Kafka containers.
/// </summary>
public sealed class InMemoryWireBrokerTransport(IOptions<EventBusOptions> options) : WireBrokerEventBusTransportBase
{
    private readonly int _capacity = Math.Max(16, options.Value.ChannelCapacity);
    private readonly ConcurrentDictionary<string, Channel<EventBusWireEnvelope>> _queues =
        new(StringComparer.OrdinalIgnoreCase);

    public override string Name => "orbit.wire-broker";

    public override string DisplayDescription => "Pluggable Wire-Serialized Broker Transport + Transactional Outbox/Inbox";

    public override int GetPendingCount(string subscriptionName) =>
        _queues.TryGetValue(subscriptionName, out Channel<EventBusWireEnvelope>? q) && q.Reader.CanCount
            ? q.Reader.Count
            : 0;

    protected override async ValueTask PublishWireAsync(
        EventBusWireEnvelope envelope,
        IReadOnlyList<TopicSubscriptionDescriptor> matchingSubscriptions,
        CancellationToken cancellationToken)
    {
        List<DeliveryReceipt> receipts = [];
        foreach (TopicSubscriptionDescriptor sub in matchingSubscriptions)
        {
            DeliveryReceipt receipt = new();
            receipts.Add(receipt);
            Channel<EventBusWireEnvelope> q = GetOrCreateQueue(sub.SubscriptionName);
            await q.Writer.WriteAsync(envelope with { Receipt = receipt }, cancellationToken);
        }

        await Task.WhenAll(receipts.Select(receipt => receipt.WaitAsync(cancellationToken)));
    }

    protected override async ValueTask ReplayWireToSubscriptionAsync(
        TopicSubscriptionDescriptor subscription,
        EventBusWireEnvelope envelope,
        CancellationToken cancellationToken)
    {
        Channel<EventBusWireEnvelope> q = GetOrCreateQueue(subscription.SubscriptionName);
        await q.Writer.WriteAsync(envelope, cancellationToken);
    }

    protected override async Task ConsumeWireAsync(
        IReadOnlyList<TopicSubscriptionDescriptor> subscriptions,
        Func<string, EventBusWireEnvelope, CancellationToken, Task> onWireMessageReceived,
        CancellationToken stoppingToken)
    {
        Task[] consumers = subscriptions
            .Select(async sub =>
            {
                Channel<EventBusWireEnvelope> q = GetOrCreateQueue(sub.SubscriptionName);
                await foreach (EventBusWireEnvelope wire in q.Reader.ReadAllAsync(stoppingToken))
                {
                    await onWireMessageReceived(sub.SubscriptionName, wire, stoppingToken);
                }
            })
            .ToArray();

        await Task.WhenAll(consumers);
    }

    private Channel<EventBusWireEnvelope> GetOrCreateQueue(string subscriptionName) =>
        _queues.GetOrAdd(
            subscriptionName,
            _ => Channel.CreateBounded<EventBusWireEnvelope>(
                new BoundedChannelOptions(_capacity)
                {
                    FullMode = BoundedChannelFullMode.Wait,
                    SingleReader = true,
                    SingleWriter = false,
                    AllowSynchronousContinuations = false
                }));
}
