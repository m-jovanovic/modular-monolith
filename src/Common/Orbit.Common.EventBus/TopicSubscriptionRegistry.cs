using System.Collections.Frozen;
using System.Collections.Immutable;
using System.Diagnostics;
using System.Threading.Channels;
using Orbit.Common.Application.EventBus;

namespace Orbit.Common.EventBus;

internal sealed record IntegrationEventEnvelope(
    IIntegrationEvent Event,
    string TopicName,
    ActivityContext? ProducerContext,
    DateTime PublishedAtUtc);

internal sealed class SubscriptionChannel
{
    private long _deliveredCount;
    private long _retriedCount;
    private long _deadLetteredCount;

    public SubscriptionChannel(
        Type eventType,
        string topicName,
        string subscriptionName,
        Type handlerType,
        int capacity)
    {
        EventType = eventType;
        TopicName = topicName;
        SubscriptionName = subscriptionName;
        HandlerType = handlerType;

        Channel = System.Threading.Channels.Channel.CreateBounded<IntegrationEventEnvelope>(
            new BoundedChannelOptions(Math.Max(16, capacity))
            {
                FullMode = BoundedChannelFullMode.Wait,
                SingleReader = true,
                SingleWriter = false,
                AllowSynchronousContinuations = false
            });
    }

    public Type EventType { get; }

    public string TopicName { get; }

    public string SubscriptionName { get; }

    public Type HandlerType { get; }

    public Channel<IntegrationEventEnvelope> Channel { get; }

    public int PendingCount => Channel.Reader.CanCount ? Channel.Reader.Count : 0;

    public long DeliveredCount => Interlocked.Read(ref _deliveredCount);

    public long RetriedCount => Interlocked.Read(ref _retriedCount);

    public long DeadLetteredCount => Interlocked.Read(ref _deadLetteredCount);

    public void RecordDelivered() => Interlocked.Increment(ref _deliveredCount);

    public void RecordRetry() => Interlocked.Increment(ref _retriedCount);

    public void RecordDeadLetter() => Interlocked.Increment(ref _deadLetteredCount);
}

public sealed class TopicSubscriptionRegistry : ISubscriptionRegistrar
{
    private readonly Lock _sync = new();
    private readonly List<SubscriptionRegistrationDescriptor> _descriptors = [];
    private FrozenDictionary<Type, ImmutableArray<SubscriptionChannel>>? _routes;
    private ImmutableArray<SubscriptionChannel> _allChannels = [];

    public TopicSubscriptionRegistry(IEnumerable<IEventBusSubscriptionConfigurator>? configurators = null)
    {
        if (configurators is null)
        {
            return;
        }

        foreach (IEventBusSubscriptionConfigurator configurator in configurators)
        {
            configurator.Configure(this);
        }
    }

    public void Subscribe<TIntegrationEvent, THandler>(string subscriptionName)
        where TIntegrationEvent : class, IIntegrationEvent
        where THandler : class, IIntegrationEventHandler<TIntegrationEvent>
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(subscriptionName);

        lock (_sync)
        {
            if (_routes is not null)
            {
                throw new InvalidOperationException(
                    $"Cannot register subscription '{subscriptionName}' after the EventBus routing table has been frozen.");
            }

            bool duplicate = _descriptors.Any(d =>
                d.EventType == typeof(TIntegrationEvent) &&
                string.Equals(d.SubscriptionName, subscriptionName, StringComparison.OrdinalIgnoreCase));

            if (duplicate)
            {
                return;
            }

            string topicName = BuildTopicName(typeof(TIntegrationEvent));
            _descriptors.Add(new SubscriptionRegistrationDescriptor(
                typeof(TIntegrationEvent),
                topicName,
                subscriptionName,
                typeof(THandler)));
        }
    }

    internal ImmutableArray<SubscriptionChannel> EnsureFrozen(int channelCapacity)
    {
        if (_routes is not null)
        {
            return _allChannels;
        }

        lock (_sync)
        {
            if (_routes is not null)
            {
                return _allChannels;
            }

            List<SubscriptionChannel> channels = _descriptors
                .Select(d => new SubscriptionChannel(
                    d.EventType,
                    d.TopicName,
                    d.SubscriptionName,
                    d.HandlerType,
                    channelCapacity))
                .ToList();

            _allChannels = [.. channels];
            _routes = channels
                .GroupBy(c => c.EventType)
                .ToFrozenDictionary(
                    g => g.Key,
                    g => g.ToImmutableArray());

            return _allChannels;
        }
    }

    internal ImmutableArray<SubscriptionChannel> GetSubscriptionsFor(Type eventType, int channelCapacity)
    {
        EnsureFrozen(channelCapacity);

        return _routes!.TryGetValue(eventType, out ImmutableArray<SubscriptionChannel> matching)
            ? matching
            : [];
    }

    internal static string BuildTopicName(Type eventType)
    {
        string raw = eventType.Name;
        const string suffix = "IntegrationEvent";
        if (raw.EndsWith(suffix, StringComparison.Ordinal) && raw.Length > suffix.Length)
        {
            raw = raw[..^suffix.Length];
        }

        return string.Concat(raw.Select((ch, i) =>
            i > 0 && char.IsUpper(ch) ? "-" + char.ToLowerInvariant(ch) : char.ToLowerInvariant(ch).ToString()));
    }

    private sealed record SubscriptionRegistrationDescriptor(
        Type EventType,
        string TopicName,
        string SubscriptionName,
        Type HandlerType);
}
