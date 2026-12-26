using System.Collections.Concurrent;
using System.Diagnostics;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;
using ModularMonolith.Common.Domain;

namespace ModularMonolith.Common.EventBus;

/// <summary>
/// Runs one subscription's handler for one event, shared by every transport: retries with exponential
/// backoff, OpenTelemetry consumer spans, delivery counters and the dead-letter list.
/// </summary>
public sealed class SubscriptionDispatcher(
    EventBusSubscriptions subscriptions,
    IServiceScopeFactory scopeFactory,
    IOptions<EventBusOptions> options,
    ILogger<SubscriptionDispatcher> logger)
{
    /// <summary>
    /// How many deliveries per consumer must be dead-lettered in a row before a subscription counts as failing. Under
    /// load that takes about 4.5 seconds with the default retries, so a short outage is still waited out.
    /// </summary>
    private const int FailFastAfter = 20;

    private readonly EventBusOptions _options = options.Value;
    private readonly ConcurrentDictionary<(Guid EventId, string Subscription), StoredDeadLetter> _deadLetters = new();
    private int _inFlight;
    private long _published;

    internal int InFlight => Volatile.Read(ref _inFlight);

    internal long Published => Interlocked.Read(ref _published);

    internal IEnumerable<DeadLetterItem> DeadLetters => _deadLetters.Values.Select(d => d.Item);

    internal void RecordPublished(string topic)
    {
        Interlocked.Increment(ref _published);
        EventBusTelemetry.PublishedCounter.Add(1, new KeyValuePair<string, object?>("topic", topic));
    }

    /// <summary>Returns <c>true</c> once the handler succeeds, or <c>false</c> after the last attempt is dead-lettered.</summary>
    public async Task<bool> DeliverAsync(
        EventBusSubscription subscription,
        IIntegrationEvent integrationEvent,
        ActivityContext producerContext,
        string transportName,
        CancellationToken cancellationToken)
    {
        Interlocked.Increment(ref _inFlight);
        try
        {
            return await DeliverWithRetryAsync(subscription, integrationEvent, producerContext, transportName, cancellationToken);
        }
        finally
        {
            Interlocked.Decrement(ref _inFlight);
        }
    }

    /// <summary>
    /// Delivers several events of a subscription that <see cref="EventBusSubscription.HandlesGroups"/> in one
    /// transaction. Returns <c>false</c> when that failed: nothing was kept, and the caller delivers each event with
    /// <see cref="DeliverAsync"/>, so a failing event uses its own attempts and does not affect the others.
    /// </summary>
    internal async Task<bool> TryDeliverGroupAsync(
        EventBusSubscription subscription,
        IReadOnlyList<(IIntegrationEvent Event, ActivityContext ProducerContext)> deliveries,
        string transportName,
        CancellationToken cancellationToken)
    {
        Interlocked.Add(ref _inFlight, deliveries.Count);
        try
        {
            await using AsyncServiceScope scope = scopeFactory.CreateAsyncScope();
            IIntegrationEventGroupHandler handler =
                (IIntegrationEventGroupHandler)scope.ServiceProvider.GetRequiredService(subscription.HandlerType);
            await handler.HandleGroupAsync(
                [.. deliveries.Select(d => d.Event)],
                index => StartProcessActivity(subscription, deliveries[index].Event, deliveries[index].ProducerContext, transportName, 1),
                cancellationToken);

            SubscriptionMetrics metrics = subscriptions.MetricsFor(subscription);
            foreach ((IIntegrationEvent delivered, _) in deliveries)
            {
                _deadLetters.TryRemove((delivered.Id, subscription.Name), out _);
                metrics.RecordDelivered();
            }

            EventBusTelemetry.DeliveredCounter.Add(deliveries.Count, TagsOf(subscription));
            return true;
        }
        catch (Exception ex) when (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested)
        {
            logger.LogWarning(
                ex,
                "Subscription {SubscriptionName} could not handle {EventCount} events in one transaction; handling them one by one.",
                subscription.Name,
                deliveries.Count);
            return false;
        }
        finally
        {
            Interlocked.Add(ref _inFlight, -deliveries.Count);
        }
    }

    private static KeyValuePair<string, object?>[] TagsOf(EventBusSubscription subscription) =>
    [
        new("topic", subscription.TopicName),
        new("subscription", subscription.Name)
    ];

    private static Activity? StartProcessActivity(
        EventBusSubscription subscription,
        IIntegrationEvent integrationEvent,
        ActivityContext producerContext,
        string transportName,
        int attempt)
    {
        Activity? activity = EventBusTelemetry.ActivitySource.StartActivity(
            $"process {subscription.Name}",
            ActivityKind.Consumer,
            producerContext);
        activity?.SetTag("messaging.system", transportName);
        activity?.SetTag("messaging.destination.name", subscription.TopicName);
        activity?.SetTag("messaging.consumer.group.name", subscription.Name);
        activity?.SetTag("messaging.message.id", integrationEvent.Id.ToString());
        activity?.SetTag("messaging.delivery.attempt", attempt);
        return activity;
    }

    internal async Task<Result> ReplayAsync(Guid deadLetterId, string transportName, CancellationToken cancellationToken)
    {
        StoredDeadLetter? stored = _deadLetters.Values.FirstOrDefault(d => d.Item.Id == deadLetterId);
        if (stored is null)
        {
            return Error.NotFound("General.NotFound", "There is no dead letter with this id.");
        }

        if (await DeliverAsync(stored.Subscription, stored.Event, default, transportName, cancellationToken))
        {
            return Result.Success();
        }

        // The failed replay replaced the stored item, so it carries the latest error.
        StoredDeadLetter latest = _deadLetters.GetValueOrDefault((stored.Event.Id, stored.Subscription.Name), stored);
        return Error.Conflict("EventBus.ReplayFailed", $"The handler failed again: {latest.Item.ErrorMessage}");
    }

    private async Task<bool> DeliverWithRetryAsync(
        EventBusSubscription subscription,
        IIntegrationEvent integrationEvent,
        ActivityContext producerContext,
        string transportName,
        CancellationToken cancellationToken)
    {
        int maxAttempts = AttemptsFor(subscription);
        SubscriptionMetrics metrics = subscriptions.MetricsFor(subscription);
        KeyValuePair<string, object?>[] tags = TagsOf(subscription);

        for (int attempt = 1; attempt <= maxAttempts; attempt++)
        {
            using Activity? activity =
                StartProcessActivity(subscription, integrationEvent, producerContext, transportName, attempt);

            try
            {
                await using AsyncServiceScope scope = scopeFactory.CreateAsyncScope();
                IIntegrationEventHandler handler =
                    (IIntegrationEventHandler)scope.ServiceProvider.GetRequiredService(subscription.HandlerType);
                await handler.Handle(integrationEvent, cancellationToken);

                _deadLetters.TryRemove((integrationEvent.Id, subscription.Name), out _);
                metrics.RecordDelivered();
                EventBusTelemetry.DeliveredCounter.Add(1, tags);
                return true;
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                activity?.SetStatus(ActivityStatusCode.Error, ex.Message);

                if (attempt >= maxAttempts)
                {
                    logger.LogError(
                        ex,
                        "Subscription {SubscriptionName} exhausted {MaxAttempts} attempts for event {EventId}; dead-lettered.",
                        subscription.Name,
                        maxAttempts,
                        integrationEvent.Id);
                    RecordDeadLetter(subscription, integrationEvent, attempt, ex);
                    metrics.RecordDeadLetter();
                    EventBusTelemetry.DeadLetteredCounter.Add(1, tags);
                    return false;
                }

                // Bound both the shift and the result so a large retry count cannot wrap to an invalid delay.
                long delay = (long)_options.InitialRetryDelayMs << Math.Min(attempt - 1, 31);
                int backoffMs = (int)Math.Clamp(delay, 0, int.MaxValue);
                logger.LogWarning(
                    ex,
                    "Subscription {SubscriptionName} failed event {EventId} on attempt {Attempt}/{MaxAttempts}; retrying in {BackoffMs}ms.",
                    subscription.Name,
                    integrationEvent.Id,
                    attempt,
                    maxAttempts,
                    backoffMs);
                metrics.RecordRetry();
                EventBusTelemetry.RetriedCounter.Add(1, tags);
                await Task.Delay(backoffMs, cancellationToken);
            }
        }

        return false;
    }

    /// <summary>
    /// How often a delivery is tried. The in-memory bus keeps the publisher, and so the event's other subscribers,
    /// waiting while a delivery is retried. A subscription that fails every event therefore gets one attempt per
    /// delivery until one succeeds; the outbox delivers the event again later. With RabbitMQ nobody waits for the
    /// handler, so it always gets every attempt.
    /// </summary>
    private int AttemptsFor(EventBusSubscription subscription)
    {
        bool failing = subscriptions.MetricsFor(subscription).FailedInARow
            >= (long)FailFastAfter * _options.EffectiveConsumerConcurrency;
        return failing && !_options.UsesRabbitMq ? 1 : Math.Max(1, _options.MaxDeliveryAttempts);
    }

    private void RecordDeadLetter(
        EventBusSubscription subscription,
        IIntegrationEvent integrationEvent,
        int attempts,
        Exception exception)
    {
        // A redelivery that fails again updates the existing entry, so its id stays stable for replay.
        _deadLetters.AddOrUpdate(
            (integrationEvent.Id, subscription.Name),
            _ => Store(Guid.CreateVersion7()),
            (_, existing) => Store(existing.Item.Id));

        StoredDeadLetter Store(Guid id) => new(
            new DeadLetterItem(
                id,
                integrationEvent.Id,
                subscription.TopicName,
                subscription.Name,
                exception.Message,
                attempts,
                DateTime.UtcNow),
            subscription,
            integrationEvent);
    }

    private sealed record StoredDeadLetter(DeadLetterItem Item, EventBusSubscription Subscription, IIntegrationEvent Event);
}
