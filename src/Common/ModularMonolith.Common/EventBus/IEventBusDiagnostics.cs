namespace ModularMonolith.Common.EventBus;

public sealed record TopicSubscriptionTelemetry(
    string TopicName,
    string EventTypeName,
    string SubscriptionName,
    string HandlerTypeName,
    int PendingMessages,
    long DeliveredCount,
    long RetriedCount,
    long DeadLetteredCount);

public sealed record DeadLetterItem(
    Guid Id,
    Guid EventId,
    string TopicName,
    string SubscriptionName,
    string ErrorMessage,
    int Attempts,
    DateTime FailedAtUtc);

public sealed record EventBusDiagnosticsSnapshot(
    long TotalPublished,
    long TotalDelivered,
    long TotalRetried,
    long TotalDeadLettered,
    int ActiveInFlight,
    IReadOnlyCollection<TopicSubscriptionTelemetry> Subscriptions,
    IReadOnlyCollection<DeadLetterItem> DeadLetters);

public interface IEventBusDiagnostics
{
    string TransportName => "modular_monolith.channels";

    string TransportDisplayDescription => "System.Threading.Channels Topic Pub/Sub + Transactional Outbox/Inbox";

    EventBusDiagnosticsSnapshot GetSnapshot();

    Task<bool> ReplayDeadLetterAsync(Guid deadLetterId, CancellationToken cancellationToken = default);

    Task<bool> WaitForIdleAsync(TimeSpan timeout, CancellationToken cancellationToken = default);
}
