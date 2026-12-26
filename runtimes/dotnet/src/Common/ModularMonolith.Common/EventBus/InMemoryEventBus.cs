using System.Collections.Frozen;
using System.Diagnostics;
using System.Threading.Channels;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;
using ModularMonolith.Common.Domain;

namespace ModularMonolith.Common.EventBus;

/// <summary>
/// Default transport: one bounded <see cref="Channel{T}"/> per subscription, routed by topic in O(1), read by
/// <see cref="EventBusOptions.ConsumerConcurrency"/> consumers.
/// <see cref="PublishAsync{TIntegrationEvent}"/> completes only after every subscriber handled the event, so a
/// dead-lettered delivery fails the publish and the outbox row stays pending for a later retry.
/// </summary>
public sealed class InMemoryEventBus : BackgroundService, IEventBus
{
    private const int MaxGroupSize = 16;

    private readonly EventBusSubscriptions _subscriptions;
    private readonly SubscriptionDispatcher _dispatcher;
    private readonly ILogger<InMemoryEventBus> _logger;
    private readonly FrozenDictionary<string, Channel<Delivery>> _channels;
    private readonly int _consumerConcurrency;

    public InMemoryEventBus(
        EventBusSubscriptions subscriptions,
        SubscriptionDispatcher dispatcher,
        IOptions<EventBusOptions> options,
        ILogger<InMemoryEventBus> logger)
    {
        _subscriptions = subscriptions;
        _dispatcher = dispatcher;
        _logger = logger;

        _consumerConcurrency = options.Value.EffectiveConsumerConcurrency;

        int capacity = Math.Max(16, options.Value.ChannelCapacity);
        _channels = subscriptions.All.ToFrozenDictionary(
            s => s.Name,
            _ => Channel.CreateBounded<Delivery>(new BoundedChannelOptions(capacity)
            {
                FullMode = BoundedChannelFullMode.Wait,
                SingleReader = _consumerConcurrency == 1,
                SingleWriter = false
            }),
            StringComparer.OrdinalIgnoreCase);
    }

    public string TransportName => "in-memory";

    public async Task PublishAsync<TIntegrationEvent>(
        TIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
        where TIntegrationEvent : IIntegrationEvent
    {
        ArgumentNullException.ThrowIfNull(integrationEvent);

        Type eventType = integrationEvent.GetType();
        string topic = EventBusSubscriptions.TopicName(eventType);
        _dispatcher.RecordPublished(topic);

        using Activity? activity = EventBusTelemetry.StartPublish(TransportName, topic, integrationEvent.Id);
        ActivityContext producerContext = activity?.Context ?? Activity.Current?.Context ?? default;

        List<Task<bool>> receipts = [];
        foreach (EventBusSubscription subscription in _subscriptions.For(eventType))
        {
            TaskCompletionSource<bool> receipt = new(TaskCreationOptions.RunContinuationsAsynchronously);
            receipts.Add(receipt.Task);
            await _channels[subscription.Name].Writer.WriteAsync(
                new Delivery(integrationEvent, producerContext, receipt),
                cancellationToken);
        }

        bool[] results = await Task.WhenAll(receipts).WaitAsync(cancellationToken);
        if (results.Any(delivered => !delivered))
        {
            throw new InvalidOperationException(
                $"At least one subscriber of '{topic}' dead-lettered event {integrationEvent.Id}; the outbox message stays pending.");
        }
    }

    public ValueTask<int> GetPendingCountAsync(string subscriptionName, CancellationToken cancellationToken = default) =>
        ValueTask.FromResult(_channels.TryGetValue(subscriptionName, out Channel<Delivery>? channel) ? channel.Reader.Count : 0);

    /// <summary>Always 0: a failed event stays in the publisher's outbox.</summary>
    public ValueTask<int> GetDeadLetterCountAsync(string subscriptionName, CancellationToken cancellationToken = default) =>
        ValueTask.FromResult(0);

    /// <summary>Nothing to move, see <see cref="GetDeadLetterCountAsync"/>.</summary>
    public Task<Result<int>> RedriveAsync(string subscriptionName, CancellationToken cancellationToken = default) =>
        Task.FromResult(Result.Success(0));

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        _logger.LogInformation(
            "In-memory event bus started with {SubscriptionCount} subscriptions, {ConsumerConcurrency} consumer(s) each.",
            _subscriptions.All.Length,
            _consumerConcurrency);

        try
        {
            await Task.WhenAll(
                from subscription in _subscriptions.All
                from _ in Enumerable.Range(0, _consumerConcurrency)
                select ConsumeAsync(subscription, stoppingToken));
        }
        finally
        {
            // No readers remain. Release writers waiting for capacity, then every queued receipt.
            foreach (Channel<Delivery> channel in _channels.Values)
            {
                channel.Writer.TryComplete(new OperationCanceledException(stoppingToken));
                while (channel.Reader.TryRead(out Delivery? pending))
                {
                    pending.Receipt.TrySetCanceled(stoppingToken);
                }
            }
        }
    }

    /// <summary>
    /// A consumer whose subscription handles groups takes what is waiting in the channel, up to
    /// <see cref="MaxGroupSize"/>, and commits it once. It never waits for more events to arrive, so a single event
    /// is handled as soon as before.
    /// </summary>
    private async Task ConsumeAsync(EventBusSubscription subscription, CancellationToken stoppingToken)
    {
        ChannelReader<Delivery> reader = _channels[subscription.Name].Reader;
        List<Delivery> group = [];
        await foreach (Delivery first in reader.ReadAllAsync(stoppingToken))
        {
            group.Clear();
            group.Add(first);
            while (subscription.HandlesGroups && group.Count < MaxGroupSize && reader.TryRead(out Delivery? next))
            {
                group.Add(next);
            }

            try
            {
                stoppingToken.ThrowIfCancellationRequested();
                bool handledTogether = group.Count > 1 && await _dispatcher.TryDeliverGroupAsync(
                    subscription,
                    [.. group.Select(d => (d.Event, d.ProducerContext))],
                    TransportName,
                    stoppingToken);

                foreach (Delivery delivery in group)
                {
                    delivery.Receipt.TrySetResult(handledTogether || await _dispatcher.DeliverAsync(
                        subscription,
                        delivery.Event,
                        delivery.ProducerContext,
                        TransportName,
                        stoppingToken));
                }
            }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
            {
                foreach (Delivery delivery in group)
                {
                    delivery.Receipt.TrySetCanceled(stoppingToken);
                }

                throw;
            }
        }
    }

    private sealed record Delivery(
        IIntegrationEvent Event,
        ActivityContext ProducerContext,
        TaskCompletionSource<bool> Receipt);
}
