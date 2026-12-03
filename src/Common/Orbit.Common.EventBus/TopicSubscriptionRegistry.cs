using System.Collections.Frozen;
using System.Collections.Immutable;
using Orbit.Common.Application.EventBus;

namespace Orbit.Common.EventBus;

internal sealed class SubscriptionMetricsEntry(TopicSubscriptionDescriptor descriptor)
{
    private long _deliveredCount;
    private long _retriedCount;
    private long _deadLetteredCount;

    public TopicSubscriptionDescriptor Descriptor { get; } = descriptor;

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
    private readonly List<TopicSubscriptionDescriptor> _descriptors = [];
    private FrozenDictionary<Type, ImmutableArray<SubscriptionMetricsEntry>>? _routes;
    private FrozenDictionary<string, SubscriptionMetricsEntry>? _bySubscriptionName;
    private ImmutableArray<SubscriptionMetricsEntry> _allEntries = [];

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
            _descriptors.Add(new TopicSubscriptionDescriptor(
                typeof(TIntegrationEvent),
                topicName,
                subscriptionName,
                typeof(THandler)));
        }
    }

    internal ImmutableArray<SubscriptionMetricsEntry> EnsureFrozen()
    {
        if (_routes is not null)
        {
            return _allEntries;
        }

        lock (_sync)
        {
            if (_routes is not null)
            {
                return _allEntries;
            }

            List<SubscriptionMetricsEntry> entries = _descriptors
                .Select(d => new SubscriptionMetricsEntry(d))
                .ToList();

            _allEntries = [.. entries];
            _bySubscriptionName = entries.ToFrozenDictionary(
                e => e.Descriptor.SubscriptionName,
                StringComparer.OrdinalIgnoreCase);
            _routes = entries
                .GroupBy(e => e.Descriptor.EventType)
                .ToFrozenDictionary(
                    g => g.Key,
                    g => g.ToImmutableArray());

            return _allEntries;
        }
    }

    internal ImmutableArray<SubscriptionMetricsEntry> GetSubscriptionsFor(Type eventType)
    {
        EnsureFrozen();

        return _routes!.TryGetValue(eventType, out ImmutableArray<SubscriptionMetricsEntry> matching)
            ? matching
            : [];
    }

    internal SubscriptionMetricsEntry? TryGetBySubscriptionName(string subscriptionName)
    {
        EnsureFrozen();
        return _bySubscriptionName!.TryGetValue(subscriptionName, out SubscriptionMetricsEntry? entry)
            ? entry
            : null;
    }

    public static string BuildTopicName(Type eventType)
    {
        ArgumentNullException.ThrowIfNull(eventType);

        string raw = eventType.Name;
        const string suffix = "IntegrationEvent";
        if (raw.EndsWith(suffix, StringComparison.Ordinal) && raw.Length > suffix.Length)
        {
            raw = raw[..^suffix.Length];
        }

        return string.Concat(raw.Select((ch, i) =>
            i > 0 && char.IsUpper(ch) ? "-" + char.ToLowerInvariant(ch) : char.ToLowerInvariant(ch).ToString()));
    }
}
