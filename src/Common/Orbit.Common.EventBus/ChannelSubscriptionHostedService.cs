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
    IEventBusTransport transport,
    ChannelEventBus eventBus,
    IServiceScopeFactory scopeFactory,
    IOptions<EventBusOptions> options,
    ILogger<ChannelSubscriptionHostedService> logger) : BackgroundService
{
    private readonly EventBusOptions _options = options.Value;

    public override Task StartAsync(CancellationToken cancellationToken)
    {
        registry.EnsureFrozen();
        return base.StartAsync(cancellationToken);
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        ImmutableArray<SubscriptionMetricsEntry> subscriptions = registry.EnsureFrozen();

        if (subscriptions.IsEmpty)
        {
            logger.LogInformation("Orbit EventBus ({Transport}) started with 0 registered topic subscriptions.", transport.Name);
            return;
        }

        logger.LogInformation(
            "Orbit EventBus ({Transport}) started with {SubscriptionCount} dedicated subscriptions across {TopicCount} topics.",
            transport.Name,
            subscriptions.Length,
            subscriptions.Select(s => s.Descriptor.TopicName).Distinct(StringComparer.Ordinal).Count());

        TopicSubscriptionDescriptor[] descriptors = subscriptions.Select(s => s.Descriptor).ToArray();

        await transport.RunConsumersAsync(
            descriptors,
            async (descriptor, packet, ct) =>
            {
                SubscriptionMetricsEntry? metricsEntry = registry.TryGetBySubscriptionName(descriptor.SubscriptionName);
                if (metricsEntry is null)
                {
                    packet.Receipt?.Complete(false);
                    return;
                }

                eventBus.EnterInFlight();
                try
                {
                    await DeliverWithRetryAsync(metricsEntry, packet, ct);
                }
                finally
                {
                    eventBus.ExitInFlight();
                }
            },
            stoppingToken);
    }

    private async Task DeliverWithRetryAsync(
        SubscriptionMetricsEntry subscription,
        EventBusDeliveryPacket packet,
        CancellationToken stoppingToken)
    {
        int maxAttempts = Math.Max(1, _options.MaxDeliveryAttempts);
        TopicSubscriptionDescriptor descriptor = subscription.Descriptor;

        for (int attempt = 1; attempt <= maxAttempts; attempt++)
        {
            using Activity? activity = EventBusTelemetry.ActivitySource.StartActivity(
                $"process {descriptor.SubscriptionName}",
                ActivityKind.Consumer,
                packet.ProducerContext ?? default);

            activity?.SetTag("messaging.system", transport.Name);
            activity?.SetTag("messaging.destination.name", descriptor.TopicName);
            activity?.SetTag("messaging.consumer.group.name", descriptor.SubscriptionName);
            activity?.SetTag("messaging.message.id", packet.MessageId.ToString());
            activity?.SetTag("messaging.delivery.attempt", attempt);

            try
            {
                IIntegrationEvent integrationEvent = ChannelEventBus.ResolveIntegrationEvent(descriptor, packet);

                await using AsyncServiceScope scope = scopeFactory.CreateAsyncScope();
                IIntegrationEventHandler handler =
                    (IIntegrationEventHandler)scope.ServiceProvider.GetRequiredService(descriptor.HandlerType);

                await handler.Handle(integrationEvent, stoppingToken);

                eventBus.ClearDeadLetter(packet.MessageId, descriptor.SubscriptionName);
                packet.Receipt?.Complete(true);
                subscription.RecordDelivered();
                EventBusTelemetry.DeliveredCounter.Add(
                    1,
                    new KeyValuePair<string, object?>("topic", descriptor.TopicName),
                    new KeyValuePair<string, object?>("subscription", descriptor.SubscriptionName));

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
                        new KeyValuePair<string, object?>("topic", descriptor.TopicName),
                        new KeyValuePair<string, object?>("subscription", descriptor.SubscriptionName));

                    int backoffMs = _options.InitialRetryDelayMs * (1 << (attempt - 1));
                    logger.LogWarning(
                        ex,
                        "Subscription {SubscriptionName} failed processing event {EventId} on attempt {Attempt}/{MaxAttempts}. Retrying in {BackoffMs}ms.",
                        descriptor.SubscriptionName,
                        packet.MessageId,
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
                        descriptor.SubscriptionName,
                        maxAttempts,
                        packet.MessageId);

                    eventBus.RecordDeadLetter(subscription, packet, attempt, ex);
                    packet.Receipt?.Complete(false);
                }
            }
        }
    }
}
