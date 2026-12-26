using System.Diagnostics;
using ModularMonolith.Common.Domain;

namespace ModularMonolith.Common.EventBus;

public sealed record TopicSubscriptionTelemetry(
    string TopicName,
    string EventTypeName,
    string SubscriptionName,
    string HandlerTypeName,
    int PendingMessages,
    long DeliveredCount,
    long RetriedCount,
    long DeadLetteredCount,
    int DeadLetterQueueMessages);

public sealed record DeadLetterItem(
    Guid Id,
    Guid EventId,
    string TopicName,
    string SubscriptionName,
    string ErrorMessage,
    int Attempts,
    DateTime FailedAtUtc);

/// <summary>Public, anonymous-safe view: counters and subscriptions, no error text.</summary>
public sealed record EventBusSnapshot(
    string Transport,
    long TotalPublished,
    long TotalDelivered,
    long TotalRetried,
    long TotalDeadLettered,
    int ActiveInFlight,
    IReadOnlyCollection<TopicSubscriptionTelemetry> Subscriptions);

/// <summary>Read model over the dispatcher and the selected transport for the system endpoints and tests.</summary>
public sealed class EventBusDiagnostics(
    IEventBus eventBus,
    EventBusSubscriptions subscriptions,
    SubscriptionDispatcher dispatcher)
{
    /// <summary>
    /// How long a snapshot waits for the broker. The web console reads the snapshot before it shows anything, so a
    /// broker that hangs must not hold it up.
    /// </summary>
    private static readonly TimeSpan QueueDepthTimeout = TimeSpan.FromSeconds(2);

    private readonly record struct QueueDepths(int Pending, int DeadLetters);

    private readonly Lock _depthReadLock = new();
    private Task<Dictionary<string, QueueDepths>>? _depthRead;

    public string TransportName => eventBus.TransportName;

    public async Task<EventBusSnapshot> GetSnapshotAsync(CancellationToken cancellationToken = default)
    {
        Dictionary<string, QueueDepths> depths = await GetQueueDepthsAsync(cancellationToken);
        List<TopicSubscriptionTelemetry> rows = [];
        foreach (EventBusSubscription subscription in subscriptions.All)
        {
            SubscriptionMetrics metrics = subscriptions.MetricsFor(subscription);
            QueueDepths depth = depths.GetValueOrDefault(subscription.Name);
            rows.Add(new TopicSubscriptionTelemetry(
                subscription.TopicName,
                subscription.EventType.Name,
                subscription.Name,
                HandlerDisplayName(subscription.HandlerType),
                depth.Pending,
                metrics.Delivered,
                metrics.Retried,
                metrics.DeadLettered,
                depth.DeadLetters));
        }

        return new EventBusSnapshot(
            eventBus.TransportName,
            dispatcher.Published,
            rows.Sum(r => r.DeliveredCount),
            rows.Sum(r => r.RetriedCount),
            rows.Sum(r => r.DeadLetteredCount),
            dispatcher.InFlight,
            rows);
    }

    /// <summary>
    /// Snapshots share a read that is still running, so a broker that hangs collects only one. Without an answer in
    /// time there are no depths, which count as zero, as they do while the broker is unreachable.
    /// </summary>
    private async Task<Dictionary<string, QueueDepths>> GetQueueDepthsAsync(CancellationToken cancellationToken)
    {
        Task<Dictionary<string, QueueDepths>> read;
        lock (_depthReadLock)
        {
            if (_depthRead is null or { IsCompleted: true })
            {
                _depthRead = ReadQueueDepthsAsync();
            }

            read = _depthRead;
        }

        try
        {
            return await read.WaitAsync(QueueDepthTimeout, cancellationToken);
        }
        catch (TimeoutException)
        {
            return [];
        }
    }

    /// <summary>Asks for every queue at the same time, because each answer takes round trips to the broker.</summary>
    private async Task<Dictionary<string, QueueDepths>> ReadQueueDepthsAsync()
    {
        string[] names = [.. subscriptions.All.Select(s => s.Name)];
        Task<int[]> pending = Task.WhenAll(names.Select(async name => await eventBus.GetPendingCountAsync(name)));
        Task<int[]> deadLetters = Task.WhenAll(names.Select(async name => await eventBus.GetDeadLetterCountAsync(name)));
        return names
            .Zip(await pending, await deadLetters)
            .ToDictionary(row => row.First, row => new QueueDepths(row.Second, row.Third));
    }

    public IReadOnlyCollection<DeadLetterItem> GetDeadLetters() =>
        dispatcher.DeadLetters.OrderByDescending(d => d.FailedAtUtc).ToArray();

    /// <summary>Runs the dead-lettered delivery's handler again in this process; succeeds only if the handler does.</summary>
    public Task<Result> ReplayDeadLetterAsync(Guid deadLetterId, CancellationToken cancellationToken = default) =>
        dispatcher.ReplayAsync(deadLetterId, eventBus.TransportName, cancellationToken);

    /// <summary>Moves a subscription's broker dead letters back to its queue and returns how many it moved.</summary>
    public async Task<Result<int>> RedriveAsync(string subscriptionName, CancellationToken cancellationToken = default) =>
        subscriptions.All.Any(s => string.Equals(s.Name, subscriptionName, StringComparison.Ordinal))
            ? await eventBus.RedriveAsync(subscriptionName, cancellationToken)
            : Error.NotFound("General.NotFound", "There is no subscription with this name.");

    public async Task<bool> WaitForIdleAsync(TimeSpan timeout, CancellationToken cancellationToken = default)
    {
        Stopwatch stopwatch = Stopwatch.StartNew();
        while (stopwatch.Elapsed < timeout)
        {
            if (await IsIdleAsync(cancellationToken))
            {
                await Task.Delay(20, cancellationToken);
                if (await IsIdleAsync(cancellationToken))
                {
                    return true;
                }
            }

            await Task.Delay(15, cancellationToken);
        }

        return false;
    }

    private async Task<bool> IsIdleAsync(CancellationToken cancellationToken)
    {
        if (dispatcher.InFlight > 0)
        {
            return false;
        }

        foreach (EventBusSubscription subscription in subscriptions.All)
        {
            if (await eventBus.GetPendingCountAsync(subscription.Name, cancellationToken) > 0)
            {
                return false;
            }
        }

        return true;
    }

    /// <summary>The idempotent inbox wrapper is generic; report the module handler it wraps.</summary>
    private static string HandlerDisplayName(Type handlerType) =>
        handlerType.IsGenericType
            ? handlerType.GetGenericArguments().FirstOrDefault(a => typeof(IIntegrationEventHandler).IsAssignableFrom(a))?.Name
              ?? handlerType.Name
            : handlerType.Name;
}
