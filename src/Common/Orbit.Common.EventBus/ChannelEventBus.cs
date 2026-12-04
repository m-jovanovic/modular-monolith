using System.Collections.Concurrent;
using System.Collections.Immutable;
using System.Diagnostics;
using System.Text.Json;
using Microsoft.Extensions.Logging;
using Orbit.Common.Application.EventBus;

namespace Orbit.Common.EventBus;

internal sealed class ChannelEventBus(
    TopicSubscriptionRegistry registry,
    IEventBusTransport transport,
    ILogger<ChannelEventBus> logger) : IEventBus, IEventBusDiagnostics
{
    private static readonly JsonSerializerOptions WireJsonOptions = new(JsonSerializerDefaults.Web);
    private readonly ConcurrentDictionary<(Guid MessageId, string Subscription), StoredDeadLetter> _deadLetters = new();
    private long _totalPublished;
    private int _activeInFlight;

    public string TransportName => transport.Name;

    public string TransportDisplayDescription => transport.DisplayDescription;

    public async Task PublishAsync<TIntegrationEvent>(
        TIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
        where TIntegrationEvent : IIntegrationEvent
    {
        ArgumentNullException.ThrowIfNull(integrationEvent);

        Type runtimeEventType = integrationEvent.GetType();
        string topicName = TopicSubscriptionRegistry.BuildTopicName(runtimeEventType);

        Interlocked.Increment(ref _totalPublished);
        EventBusTelemetry.PublishedCounter.Add(1, new KeyValuePair<string, object?>("topic", topicName));

        ImmutableArray<SubscriptionMetricsEntry> subscriptions = registry.GetSubscriptionsFor(runtimeEventType);
        if (subscriptions.IsEmpty)
        {
            logger.LogDebug(
                "Published integration event {EventId} on topic {TopicName} with 0 active subscriptions.",
                integrationEvent.Id,
                topicName);
            return;
        }

        using Activity? activity = EventBusTelemetry.ActivitySource.StartActivity(
            $"publish {topicName}",
            ActivityKind.Producer);

        activity?.SetTag("messaging.system", transport.Name);
        activity?.SetTag("messaging.destination.name", topicName);
        activity?.SetTag("messaging.message.id", integrationEvent.Id.ToString());
        activity?.SetTag("messaging.destination.subscription.count", subscriptions.Length);

        ActivityContext? producerContext = activity?.Context ?? Activity.Current?.Context;
        DateTime publishedAtUtc = DateTime.UtcNow;
        TopicSubscriptionDescriptor[] descriptors = subscriptions.Select(s => s.Descriptor).ToArray();

        await transport.PublishAsync(
            topicName,
            descriptors,
            () => CreateWireEnvelope(integrationEvent, runtimeEventType, topicName, producerContext, publishedAtUtc),
            integrationEvent,
            producerContext,
            cancellationToken);
    }

    public EventBusDiagnosticsSnapshot GetSnapshot()
    {
        ImmutableArray<SubscriptionMetricsEntry> entries = registry.EnsureFrozen();

        TopicSubscriptionTelemetry[] subscriptions = entries
            .Select(e => new TopicSubscriptionTelemetry(
                e.Descriptor.TopicName,
                e.Descriptor.EventType.Name,
                e.Descriptor.SubscriptionName,
                e.Descriptor.HandlerType.Name,
                transport.GetPendingCount(e.Descriptor.SubscriptionName),
                e.DeliveredCount,
                e.RetriedCount,
                e.DeadLetteredCount))
            .OrderBy(s => s.TopicName, StringComparer.Ordinal)
            .ThenBy(s => s.SubscriptionName, StringComparer.Ordinal)
            .ToArray();

        DeadLetterItem[] deadLetters = _deadLetters.Values
            .Select(d => d.Item)
            .OrderByDescending(d => d.FailedAtUtc)
            .ToArray();

        return new EventBusDiagnosticsSnapshot(
            Interlocked.Read(ref _totalPublished),
            subscriptions.Sum(s => s.DeliveredCount),
            subscriptions.Sum(s => s.RetriedCount),
            subscriptions.Sum(s => s.DeadLetteredCount),
            Volatile.Read(ref _activeInFlight),
            subscriptions,
            deadLetters);
    }

    public async Task<bool> ReplayDeadLetterAsync(Guid deadLetterId, CancellationToken cancellationToken = default)
    {
        StoredDeadLetter? stored = _deadLetters.Values.FirstOrDefault(value => value.Item.Id == deadLetterId);
        if (stored is null)
        {
            return false;
        }

        await transport.ReplayAsync(stored.Subscription.Descriptor, stored.Packet, cancellationToken);
        return true;
    }

    public async Task<bool> WaitForIdleAsync(TimeSpan timeout, CancellationToken cancellationToken = default)
    {
        ImmutableArray<SubscriptionMetricsEntry> entries = registry.EnsureFrozen();
        Stopwatch sw = Stopwatch.StartNew();

        while (sw.Elapsed < timeout)
        {
            bool anyPending = Volatile.Read(ref _activeInFlight) > 0 ||
                              entries.Any(e => transport.GetPendingCount(e.Descriptor.SubscriptionName) > 0);

            if (!anyPending)
            {
                await Task.Delay(20, cancellationToken);
                if (Volatile.Read(ref _activeInFlight) == 0 &&
                    entries.All(e => transport.GetPendingCount(e.Descriptor.SubscriptionName) == 0))
                {
                    return true;
                }
            }

            await Task.Delay(15, cancellationToken);
        }

        return false;
    }

    internal static IIntegrationEvent ResolveIntegrationEvent(
        TopicSubscriptionDescriptor subscription,
        EventBusDeliveryPacket packet)
    {
        if (packet.InMemoryEvent is not null)
        {
            return packet.InMemoryEvent;
        }

        if (packet.WireEnvelope is not null)
        {
            object? deserialized = JsonSerializer.Deserialize(
                packet.WireEnvelope.PayloadUtf8Json.Span,
                subscription.EventType,
                WireJsonOptions);

            if (deserialized is IIntegrationEvent typed)
            {
                return typed;
            }
        }

        throw new InvalidOperationException(
            $"Unable to deserialize integration event payload for subscription '{subscription.SubscriptionName}' ({subscription.EventType.FullName}).");
    }

    internal void ClearDeadLetter(Guid messageId, string subscriptionName) =>
        _deadLetters.TryRemove((messageId, subscriptionName), out _);

    internal void EnterInFlight() => Interlocked.Increment(ref _activeInFlight);

    internal void ExitInFlight() => Interlocked.Decrement(ref _activeInFlight);

    internal void RecordDeadLetter(
        SubscriptionMetricsEntry subscription,
        EventBusDeliveryPacket packet,
        int attempts,
        Exception exception)
    {
        subscription.RecordDeadLetter();
        EventBusTelemetry.DeadLetteredCounter.Add(
            1,
            new KeyValuePair<string, object?>("topic", subscription.Descriptor.TopicName),
            new KeyValuePair<string, object?>("subscription", subscription.Descriptor.SubscriptionName));

        Guid id = Guid.NewGuid();
        DeadLetterItem item = new(
            id,
            packet.MessageId,
            subscription.Descriptor.TopicName,
            subscription.Descriptor.SubscriptionName,
            exception.Message,
            attempts,
            DateTime.UtcNow);

        _deadLetters.TryAdd((packet.MessageId, subscription.Descriptor.SubscriptionName), new StoredDeadLetter(item, subscription, packet));
    }

    private static EventBusWireEnvelope CreateWireEnvelope(
        IIntegrationEvent integrationEvent,
        Type runtimeEventType,
        string topicName,
        ActivityContext? producerContext,
        DateTime publishedAtUtc)
    {
        byte[] utf8Json = JsonSerializer.SerializeToUtf8Bytes(integrationEvent, runtimeEventType, WireJsonOptions);
        string? traceParent = null;
        if (producerContext is ActivityContext ctx && ctx.TraceId != default)
        {
            string flags = ctx.TraceFlags.HasFlag(ActivityTraceFlags.Recorded) ? "01" : "00";
            traceParent = $"00-{ctx.TraceId}-{ctx.SpanId}-{flags}";
        }
        string? traceState = producerContext?.TraceState;

        return new EventBusWireEnvelope(
            integrationEvent.Id,
            topicName,
            runtimeEventType.FullName ?? runtimeEventType.Name,
            utf8Json,
            traceParent,
            traceState,
            publishedAtUtc);
    }

    private sealed record StoredDeadLetter(
        DeadLetterItem Item,
        SubscriptionMetricsEntry Subscription,
        EventBusDeliveryPacket Packet);
}
