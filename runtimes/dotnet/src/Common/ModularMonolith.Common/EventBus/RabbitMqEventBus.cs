using System.Collections.Concurrent;
using System.Diagnostics;
using System.Text;
using System.Text.Json;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;
using ModularMonolith.Common.Domain;
using RabbitMQ.Client;
using RabbitMQ.Client.Events;

namespace ModularMonolith.Common.EventBus;

/// <summary>
/// RabbitMQ transport (<c>EventBus:Transport=RabbitMq</c>). Topology, identical in every runtime:
/// <list type="bullet">
/// <item>durable topic exchange <c>{Exchange}</c>, routing key = topic (<c>order-placed</c>);</item>
/// <item>one durable queue per subscription (<c>inventory.order-placed</c>) bound to its topic;</item>
/// <item>failed deliveries (after in-process retries) are rejected into <c>{subscription}.dead-letter</c>
/// through the direct exchange <c>{Exchange}.dead-letter</c>.</item>
/// </list>
/// Messages are camelCase JSON with <c>message_id</c>, <c>type</c> = topic and a W3C <c>traceparent</c> header.
/// Publishing waits for the broker's publisher confirm; consumers ack only after the inbox handler committed.
/// Each queue is consumed with prefetch and handler concurrency <see cref="EventBusOptions.ConsumerConcurrency"/>.
/// </summary>
public sealed class RabbitMqEventBus(
    EventBusSubscriptions subscriptions,
    SubscriptionDispatcher dispatcher,
    IOptions<EventBusOptions> options,
    ILogger<RabbitMqEventBus> logger) : BackgroundService, IEventBus
{
    private static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web);
    private readonly RabbitMqOptions _options = options.Value.RabbitMq;
    private readonly SemaphoreSlim _connectLock = new(1, 1);
    private readonly SemaphoreSlim _topologyLock = new(1, 1);
    private readonly ConcurrentDictionary<string, int> _unacked = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentBag<IChannel> _idlePublishChannels = [];
    private IConnection? _connection;
    private IChannel? _topologyChannel;

    public string TransportName => "rabbitmq";

    private string DeadLetterExchange => $"{_options.Exchange}.dead-letter";

    private static string DeadLetterQueue(string subscriptionName) => $"{subscriptionName}.dead-letter";

    public async Task PublishAsync<TIntegrationEvent>(
        TIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
        where TIntegrationEvent : IIntegrationEvent
    {
        ArgumentNullException.ThrowIfNull(integrationEvent);

        Type eventType = integrationEvent.GetType();
        string topic = EventBusSubscriptions.TopicName(eventType);
        dispatcher.RecordPublished(topic);

        using Activity? activity = EventBusTelemetry.StartPublish(TransportName, topic, integrationEvent.Id);
        BasicProperties properties = new()
        {
            MessageId = integrationEvent.Id.ToString(),
            Type = topic,
            ContentType = "application/json",
            DeliveryMode = DeliveryModes.Persistent,
            Timestamp = new AmqpTimestamp(DateTimeOffset.UtcNow.ToUnixTimeSeconds()),
            Headers = new Dictionary<string, object?>()
        };
        if (EventBusTelemetry.ToTraceParent(activity?.Context ?? Activity.Current?.Context) is string traceParent)
        {
            properties.Headers["traceparent"] = traceParent;
        }

        byte[] body = JsonSerializer.SerializeToUtf8Bytes(integrationEvent, eventType, JsonOptions);

        await EnsureConnectedAsync(cancellationToken);
        IChannel channel = await RentPublishChannelAsync(cancellationToken);
        try
        {
            // Tracked confirms also throw on a mandatory return. Some topics intentionally have no subscribers.
            bool mandatory = !subscriptions.For(eventType).IsEmpty;
            await channel.BasicPublishAsync(_options.Exchange, topic, mandatory, properties, body, cancellationToken);
        }
        finally
        {
            _idlePublishChannels.Add(channel);
        }
    }

    public async ValueTask<int> GetPendingCountAsync(string subscriptionName, CancellationToken cancellationToken = default) =>
        _unacked.GetValueOrDefault(subscriptionName) + await GetQueueDepthAsync(subscriptionName, cancellationToken);

    public ValueTask<int> GetDeadLetterCountAsync(string subscriptionName, CancellationToken cancellationToken = default) =>
        GetQueueDepthAsync(DeadLetterQueue(subscriptionName), cancellationToken);

    /// <summary>
    /// Publishes each dead letter to the subscription's own queue (not to its topic, which would reach every
    /// subscriber) and acks it once the broker has the copy. If anything fails in between, the message is still in
    /// the dead-letter queue; at worst it is delivered twice, which the inbox ignores.
    /// </summary>
    public async Task<Result<int>> RedriveAsync(string subscriptionName, CancellationToken cancellationToken = default)
    {
        int moved = 0;
        try
        {
            if (_connection is not { IsOpen: true } connection)
            {
                throw new InvalidOperationException("RabbitMQ is not connected.");
            }

            // Disposing the channel returns a message that was read but not acked to the dead-letter queue.
            await using IChannel channel = await CreateConfirmingChannelAsync(connection, cancellationToken);
            string deadLetterQueue = DeadLetterQueue(subscriptionName);
            QueueDeclareOk source = await channel.QueueDeclarePassiveAsync(deadLetterQueue, cancellationToken);

            // Fail before reading the first message if the destination is already missing.
            await channel.QueueDeclarePassiveAsync(subscriptionName, cancellationToken);

            // Only what is there now: a message that fails again comes back to this queue.
            while (moved < source.MessageCount &&
                   await channel.BasicGetAsync(deadLetterQueue, autoAck: false, cancellationToken) is { } message)
            {
                // The queue can disappear after the passive check. Require a route for every copy.
                await channel.BasicPublishAsync(
                    exchange: string.Empty,
                    routingKey: subscriptionName,
                    mandatory: true,
                    CopyProperties(message.BasicProperties),
                    message.Body,
                    cancellationToken);
                await channel.BasicAckAsync(message.DeliveryTag, multiple: false, cancellationToken);
                moved++;
            }

            return moved;
        }
        catch (Exception ex) when (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested)
        {
            logger.LogError(
                ex,
                "Redriving the dead letters of {SubscriptionName} failed after {Moved} message(s).",
                subscriptionName,
                moved);
            return Error.Unavailable(
                "The message broker is unavailable. Messages that were not moved are still in the dead-letter queue.");
        }
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        bool isRetry = false;
        while (true)
        {
            try
            {
                if (isRetry)
                {
                    await DropConnectionAsync(stoppingToken);
                }

                await EnsureConnectedAsync(stoppingToken);
                break;
            }
            catch (Exception ex) when (!stoppingToken.IsCancellationRequested)
            {
                isRetry = true;
                logger.LogWarning(ex, "RabbitMQ is unreachable; retrying in 2s.");
                await Task.Delay(TimeSpan.FromSeconds(2), stoppingToken);
            }
        }

        await Task.WhenAll(subscriptions.All.Select(subscription => ConsumeAsync(subscription, stoppingToken)));
    }

    private async Task ConsumeAsync(EventBusSubscription subscription, CancellationToken stoppingToken)
    {
        ushort concurrency = (ushort)Math.Min(options.Value.EffectiveConsumerConcurrency, ushort.MaxValue);
        bool retry = false;
        while (!stoppingToken.IsCancellationRequested)
        {
            try
            {
                await using IChannel channel = await _connection!.CreateChannelAsync(
                    new CreateChannelOptions(
                        publisherConfirmationsEnabled: false,
                        publisherConfirmationTrackingEnabled: false,
                        consumerDispatchConcurrency: concurrency),
                    stoppingToken);
                if (retry)
                {
                    await DeclareSubscriptionAsync(channel, subscription, stoppingToken);
                }

                await channel.BasicQosAsync(0, concurrency, global: false, stoppingToken);
                TaskCompletionSource cancelled = new(TaskCreationOptions.RunContinuationsAsynchronously);
                AsyncEventingBasicConsumer consumer = new(channel);
                consumer.ReceivedAsync += (_, delivery) => HandleDeliveryAsync(channel, subscription, delivery, stoppingToken);
                // A server-side basic.cancel can leave the connection open, so connection recovery never runs.
                consumer.UnregisteredAsync += (_, _) =>
                {
                    cancelled.TrySetResult();
                    return Task.CompletedTask;
                };
                await channel.BasicConsumeAsync(subscription.Name, autoAck: false, consumer, stoppingToken);
                logger.LogInformation("RabbitMQ consuming {SubscriptionName} with concurrency {ConsumerConcurrency}.",
                    subscription.Name, concurrency);
                await cancelled.Task.WaitAsync(stoppingToken);
                logger.LogWarning("RabbitMQ cancelled {SubscriptionName}. Resubscribing in 2s.", subscription.Name);
            }
            catch (Exception ex) when (!stoppingToken.IsCancellationRequested)
            {
                logger.LogWarning(ex, "RabbitMQ subscription {SubscriptionName} failed. Retrying in 2s.", subscription.Name);
            }

            retry = true;
            await Task.Delay(TimeSpan.FromSeconds(2), stoppingToken);
        }
    }

    public override async Task StopAsync(CancellationToken cancellationToken)
    {
        await base.StopAsync(cancellationToken);
        if (_connection is not null)
        {
            await _connection.CloseAsync(cancellationToken);
        }
    }

    public override void Dispose()
    {
        foreach (IChannel channel in _idlePublishChannels)
        {
            channel.Dispose();
        }

        _topologyChannel?.Dispose();
        _connection?.Dispose();
        _connectLock.Dispose();
        _topologyLock.Dispose();
        base.Dispose();
    }

    private async Task HandleDeliveryAsync(
        IChannel channel,
        EventBusSubscription subscription,
        BasicDeliverEventArgs delivery,
        CancellationToken stoppingToken)
    {
        _unacked.AddOrUpdate(subscription.Name, 1, (_, count) => count + 1);
        try
        {
            IIntegrationEvent? integrationEvent;
            try
            {
                integrationEvent = JsonSerializer.Deserialize(delivery.Body.Span, subscription.EventType, JsonOptions) as IIntegrationEvent;
            }
            catch (JsonException ex)
            {
                logger.LogError(ex, "Subscription {SubscriptionName} received an unreadable message; dead-lettered.", subscription.Name);
                integrationEvent = null;
            }

            bool delivered = integrationEvent is not null && await dispatcher.DeliverAsync(
                subscription,
                integrationEvent,
                ReadParentContext(delivery.BasicProperties),
                TransportName,
                stoppingToken);

            if (delivered)
            {
                await channel.BasicAckAsync(delivery.DeliveryTag, multiple: false, stoppingToken);
            }
            else
            {
                await channel.BasicNackAsync(delivery.DeliveryTag, multiple: false, requeue: false, stoppingToken);
            }
        }
        finally
        {
            _unacked.AddOrUpdate(subscription.Name, 0, (_, count) => count - 1);
        }
    }

    private static ActivityContext ReadParentContext(IReadOnlyBasicProperties properties)
    {
        if (properties.Headers?.TryGetValue("traceparent", out object? raw) == true &&
            raw is byte[] bytes &&
            ActivityContext.TryParse(Encoding.UTF8.GetString(bytes), null, isRemote: true, out ActivityContext parsed))
        {
            return parsed;
        }

        return default;
    }

    /// <summary>What a publish sets, without the <c>x-death</c> headers the broker added to the dead letter.</summary>
    private static BasicProperties CopyProperties(IReadOnlyBasicProperties source)
    {
        BasicProperties properties = new()
        {
            MessageId = source.MessageId,
            Type = source.Type,
            ContentType = source.ContentType,
            DeliveryMode = DeliveryModes.Persistent,
            Timestamp = source.Timestamp,
            Headers = new Dictionary<string, object?>()
        };
        if (source.Headers?.TryGetValue("traceparent", out object? traceParent) == true)
        {
            properties.Headers["traceparent"] = traceParent;
        }

        return properties;
    }

    /// <summary>The queue's ready messages, or 0 while the broker is unreachable.</summary>
    private async ValueTask<int> GetQueueDepthAsync(string queue, CancellationToken cancellationToken)
    {
        if (_topologyChannel is not { IsOpen: true } channel)
        {
            return 0;
        }

        await _topologyLock.WaitAsync(cancellationToken);
        try
        {
            return (int)await channel.MessageCountAsync(queue, cancellationToken);
        }
        catch (Exception ex) when (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested)
        {
            logger.LogDebug(ex, "Could not read the depth of RabbitMQ queue {Queue}.", queue);
            return 0;
        }
        finally
        {
            _topologyLock.Release();
        }
    }

    /// <summary>
    /// A channel carries one publish at a time, and a publish waits for the broker's confirm. So that concurrent
    /// publishers (the outbox workers) do not queue behind each other, each takes an idle channel, or opens one:
    /// there are never more channels than publishers at the same time.
    /// </summary>
    private async ValueTask<IChannel> RentPublishChannelAsync(CancellationToken cancellationToken)
    {
        while (_idlePublishChannels.TryTake(out IChannel? idle))
        {
            if (idle.IsOpen)
            {
                return idle;
            }

            await idle.DisposeAsync();
        }

        return await CreateConfirmingChannelAsync(_connection!, cancellationToken);
    }

    /// <summary>A channel on which a publish completes only once the broker has confirmed it.</summary>
    private static Task<IChannel> CreateConfirmingChannelAsync(IConnection connection, CancellationToken cancellationToken) =>
        connection.CreateChannelAsync(
            new CreateChannelOptions(publisherConfirmationsEnabled: true, publisherConfirmationTrackingEnabled: true),
            cancellationToken);

    private async Task EnsureConnectedAsync(CancellationToken cancellationToken)
    {
        if (_topologyChannel is { IsOpen: true })
        {
            return;
        }

        await _connectLock.WaitAsync(cancellationToken);
        try
        {
            if (_topologyChannel is { IsOpen: true })
            {
                return;
            }

            ConnectionFactory factory = new()
            {
                Uri = new Uri(_options.ConnectionString),
                ClientProvidedName = "modular-monolith",
                AutomaticRecoveryEnabled = true
            };

            _connection ??= await factory.CreateConnectionAsync(cancellationToken);
            IChannel channel = await _connection.CreateChannelAsync(cancellationToken: cancellationToken);

            // Publish only after every subscription queue exists, so no event is routed to nowhere.
            await DeclareTopologyAsync(channel, cancellationToken);
            _topologyChannel = channel;
        }
        finally
        {
            _connectLock.Release();
        }
    }

    /// <summary>Closes the connection, and with it every channel and consumer that a failed attempt left behind.</summary>
    private async Task DropConnectionAsync(CancellationToken cancellationToken)
    {
        await _connectLock.WaitAsync(cancellationToken);
        try
        {
            IConnection? connection = _connection;
            _topologyChannel = null;
            _connection = null;
            if (connection is not null)
            {
                await connection.DisposeAsync();
            }
        }
        finally
        {
            _connectLock.Release();
        }
    }

    private async Task DeclareTopologyAsync(IChannel channel, CancellationToken cancellationToken)
    {
        await channel.ExchangeDeclareAsync(_options.Exchange, ExchangeType.Topic, durable: true, autoDelete: false, cancellationToken: cancellationToken);
        await channel.ExchangeDeclareAsync(DeadLetterExchange, ExchangeType.Direct, durable: true, autoDelete: false, cancellationToken: cancellationToken);

        foreach (EventBusSubscription subscription in subscriptions.All)
        {
            await DeclareSubscriptionAsync(channel, subscription, cancellationToken);
        }
    }

    private async Task DeclareSubscriptionAsync(IChannel channel, EventBusSubscription subscription, CancellationToken cancellationToken)
    {
        string deadLetterQueue = DeadLetterQueue(subscription.Name);
        await channel.QueueDeclareAsync(deadLetterQueue, durable: true, exclusive: false, autoDelete: false, cancellationToken: cancellationToken);
        await channel.QueueBindAsync(deadLetterQueue, DeadLetterExchange, subscription.Name, cancellationToken: cancellationToken);

        Dictionary<string, object?> arguments = new()
        {
            ["x-dead-letter-exchange"] = DeadLetterExchange,
            ["x-dead-letter-routing-key"] = subscription.Name
        };
        await channel.QueueDeclareAsync(subscription.Name, durable: true, exclusive: false, autoDelete: false, arguments, cancellationToken: cancellationToken);
        await channel.QueueBindAsync(subscription.Name, _options.Exchange, subscription.TopicName, cancellationToken: cancellationToken);
    }
}
