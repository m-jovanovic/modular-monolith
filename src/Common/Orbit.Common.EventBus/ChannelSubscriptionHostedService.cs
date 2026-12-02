using System.Collections.Immutable;
using System.Diagnostics;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;
using Orbit.Common.Application.EventBus;

namespace Orbit.Common.EventBus;

internal sealed class ChannelSubscriptionHostedService(
    TopicSubscriptionRegistry registry,
    ChannelEventBus eventBus,
    IServiceScopeFactory scopeFactory,
    IOptions<EventBusOptions> options,
    ILogger<ChannelSubscriptionHostedService> logger) : BackgroundService
{
    private readonly EventBusOptions _options = options.Value;

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        ImmutableArray<SubscriptionChannel> subscriptions = registry.EnsureFrozen(_options.ChannelCapacity);

        if (subscriptions.IsEmpty)
        {
            logger.LogInformation("Orbit Channel EventBus started with 0 registered topic subscriptions.");
            return;
        }

        logger.LogInformation(
            "Orbit Channel EventBus started with {SubscriptionCount} dedicated subscription channels across {TopicCount} topics.",
            subscriptions.Length,
            subscriptions.Select(s => s.TopicName).Distinct(StringComparer.Ordinal).Count());

        Task[] consumerLoops = subscriptions
            .Select(subscription => ConsumeSubscriptionLoopAsync(subscription, stoppingToken))
            .ToArray();

        await Task.WhenAll(consumerLoops);
    }

    private async Task ConsumeSubscriptionLoopAsync(
        SubscriptionChannel subscription,
        CancellationToken stoppingToken)
    {
        await foreach (IntegrationEventEnvelope envelope in subscription.Channel.Reader.ReadAllAsync(stoppingToken))
        {
            eventBus.EnterInFlight();
            try
            {
                await DeliverWithRetryAsync(subscription, envelope, stoppingToken);
            }
            finally
            {
                eventBus.ExitInFlight();
            }
        }
    }

    private async Task DeliverWithRetryAsync(
        SubscriptionChannel subscription,
        IntegrationEventEnvelope envelope,
        CancellationToken stoppingToken)
    {
        int maxAttempts = Math.Max(1, _options.MaxDeliveryAttempts);

        for (int attempt = 1; attempt <= maxAttempts; attempt++)
        {
            using Activity? activity = EventBusTelemetry.ActivitySource.StartActivity(
                $"process {subscription.SubscriptionName}",
                ActivityKind.Consumer,
                envelope.ProducerContext ?? default);

            activity?.SetTag("messaging.system", "orbit.channels");
            activity?.SetTag("messaging.destination.name", subscription.TopicName);
            activity?.SetTag("messaging.consumer.group.name", subscription.SubscriptionName);
            activity?.SetTag("messaging.message.id", envelope.Event.Id.ToString());
            activity?.SetTag("messaging.delivery.attempt", attempt);

            try
            {
                await using AsyncServiceScope scope = scopeFactory.CreateAsyncScope();
                IIntegrationEventHandler handler =
                    (IIntegrationEventHandler)scope.ServiceProvider.GetRequiredService(subscription.HandlerType);

                await handler.Handle(envelope.Event, stoppingToken);

                subscription.RecordDelivered();
                EventBusTelemetry.DeliveredCounter.Add(
                    1,
                    new KeyValuePair<string, object?>("topic", subscription.TopicName),
                    new KeyValuePair<string, object?>("subscription", subscription.SubscriptionName));

                return;
            }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                activity?.SetStatus(ActivityStatusCode.Error, ex.Message);

                if (attempt < maxAttempts)
                {
                    subscription.RecordRetry();
                    EventBusTelemetry.RetriedCounter.Add(
                        1,
                        new KeyValuePair<string, object?>("topic", subscription.TopicName),
                        new KeyValuePair<string, object?>("subscription", subscription.SubscriptionName));

                    int backoffMs = _options.InitialRetryDelayMs * (1 << (attempt - 1));
                    logger.LogWarning(
                        ex,
                        "Subscription {SubscriptionName} failed processing event {EventId} on attempt {Attempt}/{MaxAttempts}. Retrying in {BackoffMs}ms.",
                        subscription.SubscriptionName,
                        envelope.Event.Id,
                        attempt,
                        maxAttempts,
                        backoffMs);

                    await Task.Delay(backoffMs, stoppingToken);
                }
                else
                {
                    logger.LogError(
                        ex,
                        "Subscription {SubscriptionName} exhausted {MaxAttempts} attempts for event {EventId}. Moving to dead-letter queue.",
                        subscription.SubscriptionName,
                         maxAttempts,
                        envelope.Event.Id);

                    eventBus.RecordDeadLetter(subscription, envelope, attempt, ex);
                }
            }
        }
    }
}
