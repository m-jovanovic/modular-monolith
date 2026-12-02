using System.Collections.Concurrent;
using System.Collections.Immutable;
using System.Diagnostics;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;
using Orbit.Common.Application.EventBus;

namespace Orbit.Common.EventBus;

internal sealed class ChannelEventBus(
    TopicSubscriptionRegistry registry,
    IOptions<EventBusOptions> options,
    ILogger<ChannelEventBus> logger) : IEventBus, IEventBusDiagnostics
{
    private readonly EventBusOptions _options = options.Value;
    private readonly ConcurrentDictionary<Guid, StoredDeadLetter> _deadLetters = new();
    private long _totalPublished;
    private int _activeInFlight;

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

        ImmutableArray<SubscriptionChannel> subscriptions =
            registry.GetSubscriptionsFor(runtimeEventType, _options.ChannelCapacity);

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

        activity?.SetTag("messaging.system", "orbit.channels");
        activity?.SetTag("messaging.destination.name", topicName);
        activity?.SetTag("messaging.message.id", integrationEvent.Id.ToString());
        activity?.SetTag("messaging.destination.subscription.count", subscriptions.Length);

        IntegrationEventEnvelope envelope = new(
            integrationEvent,
            topicName,
            activity?.Context ?? Activity.Current?.Context,
            DateTime.UtcNow);

        foreach (SubscriptionChannel subscription in subscriptions)
        {
            await subscription.Channel.Writer.WriteAsync(envelope, cancellationToken);
        }
    }

    public EventBusDiagnosticsSnapshot GetSnapshot()
    {
        ImmutableArray<SubscriptionChannel> channels = registry.EnsureFrozen(_options.ChannelCapacity);

        TopicSubscriptionTelemetry[] subscriptions = channels
            .Select(c => new TopicSubscriptionTelemetry(
                c.TopicName,
                c.EventType.Name,
                c.SubscriptionName,
                c.HandlerType.Name,
                c.PendingCount,
                c.DeliveredCount,
                c.RetriedCount,
                c.DeadLetteredCount))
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
        if (!_deadLetters.TryRemove(deadLetterId, out StoredDeadLetter? stored))
        {
            return false;
        }

        await stored.TargetChannel.Channel.Writer.WriteAsync(stored.Envelope, cancellationToken);
        return true;
    }

    public async Task<bool> WaitForIdleAsync(TimeSpan timeout, CancellationToken cancellationToken = default)
    {
        ImmutableArray<SubscriptionChannel> channels = registry.EnsureFrozen(_options.ChannelCapacity);
        Stopwatch sw = Stopwatch.StartNew();

        while (sw.Elapsed < timeout)
        {
            bool anyPending = Volatile.Read(ref _activeInFlight) > 0 ||
                              channels.Any(c => c.PendingCount > 0);

            if (!anyPending)
            {
                await Task.Delay(20, cancellationToken);
                if (Volatile.Read(ref _activeInFlight) == 0 && channels.All(c => c.PendingCount == 0))
                {
                    return true;
                }
            }

            await Task.Delay(15, cancellationToken);
        }

        return false;
    }

    internal void EnterInFlight() => Interlocked.Increment(ref _activeInFlight);

    internal void ExitInFlight() => Interlocked.Decrement(ref _activeInFlight);

    internal void RecordDeadLetter(
        SubscriptionChannel subscription,
        IntegrationEventEnvelope envelope,
        int attempts,
        Exception exception)
    {
        subscription.RecordDeadLetter();
        EventBusTelemetry.DeadLetteredCounter.Add(
            1,
            new KeyValuePair<string, object?>("topic", subscription.TopicName),
            new KeyValuePair<string, object?>("subscription", subscription.SubscriptionName));

        Guid id = Guid.NewGuid();
        DeadLetterItem item = new(
            id,
            envelope.Event.Id,
            subscription.TopicName,
            subscription.SubscriptionName,
            exception.Message,
            attempts,
            DateTime.UtcNow);

        _deadLetters[id] = new StoredDeadLetter(item, subscription, envelope);
    }

    private sealed record StoredDeadLetter(
        DeadLetterItem Item,
        SubscriptionChannel TargetChannel,
        IntegrationEventEnvelope Envelope);
}
