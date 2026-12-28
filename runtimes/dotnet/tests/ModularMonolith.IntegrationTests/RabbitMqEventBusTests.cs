using System.Collections.Concurrent;
using System.Diagnostics;
using System.Text;
using DotNet.Testcontainers.Containers;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using RabbitMQ.Client;
using RabbitMQ.Client.Exceptions;
using Testcontainers.RabbitMq;
using Xunit;

namespace ModularMonolith.IntegrationTests;

/// <summary>
/// One broker for every test of the class, because a broker takes seconds to start. Each test gets a virtual host of its
/// own, so that no test sees another's exchange or queues.
/// </summary>
public sealed class RabbitMqBroker : IAsyncLifetime
{
    public RabbitMqContainer Container { get; } = new RabbitMqBuilder("rabbitmq:4-management-alpine").Build();

    public Task InitializeAsync() => Container.StartAsync();

    public Task DisposeAsync() => Container.DisposeAsync().AsTask();

    public async Task<string> CreateVirtualHostAsync()
    {
        Uri server = new(Container.GetConnectionString());
        string user = server.UserInfo.Split(':')[0];
        string virtualHost = $"test-{Guid.NewGuid():N}";
        ExecResult result = await Container.ExecAsync(
            ["sh", "-c", $"rabbitmqctl add_vhost {virtualHost} && rabbitmqctl set_permissions -p {virtualHost} {user} '.*' '.*' '.*'"]);
        Assert.True(result.ExitCode == 0, result.Stderr);
        return new UriBuilder(server) { Path = virtualHost }.Uri.ToString();
    }
}

/// <summary>Exercises the RabbitMQ transport against a real broker: topic routing, retries and the dead-letter queue.</summary>
public sealed class RabbitMqEventBusTests(RabbitMqBroker broker) : IClassFixture<RabbitMqBroker>, IAsyncLifetime
{
    private string _connectionString = null!;

    public sealed record PingIntegrationEvent(Guid Id, DateTime OccurredOnUtc, string Payload)
        : IntegrationEvent(Id, OccurredOnUtc);

    public sealed record PongIntegrationEvent(Guid Id, DateTime OccurredOnUtc)
        : IntegrationEvent(Id, OccurredOnUtc);

    public sealed record UnsubscribedIntegrationEvent(Guid Id, DateTime OccurredOnUtc)
        : IntegrationEvent(Id, OccurredOnUtc);

    public sealed record GatedIntegrationEvent(Guid Id, DateTime OccurredOnUtc, int Number)
        : IntegrationEvent(Id, OccurredOnUtc);

    public sealed class Probe
    {
        private readonly TaskCompletionSource _gate = new(TaskCreationOptions.RunContinuationsAsynchronously);
        private int _insideGate;
        private int _maxInsideGate;

        public int InsideGate => Volatile.Read(ref _insideGate);

        public int MaxInsideGate => Volatile.Read(ref _maxInsideGate);

        public ConcurrentBag<int> Gated { get; } = [];

        public void OpenGate() => _gate.TrySetResult();

        /// <summary>Keeps the delivery inside its handler, unacked, until the test opens the gate.</summary>
        public async Task PassGateAsync(int number, CancellationToken cancellationToken)
        {
            int inside = Interlocked.Increment(ref _insideGate);
            int max;
            while ((max = Volatile.Read(ref _maxInsideGate)) < inside && Interlocked.CompareExchange(ref _maxInsideGate, inside, max) != max)
            {
                // Another delivery raised the maximum first; compare again.
            }

            try
            {
                await _gate.Task.WaitAsync(TimeSpan.FromSeconds(60), cancellationToken);
            }
            finally
            {
                Interlocked.Decrement(ref _insideGate);
            }

            Gated.Add(number);
        }

        public ConcurrentBag<string> Received { get; } = [];

        public ConcurrentBag<Guid> Pongs { get; } = [];

        /// <summary>Events that the subscription which fails at first handled in the end.</summary>
        public ConcurrentBag<PingIntegrationEvent> Recovered { get; } = [];

        private int _failuresRemaining;

        public int FailuresRemaining
        {
            get => Volatile.Read(ref _failuresRemaining);
            set => Volatile.Write(ref _failuresRemaining, value);
        }

        public bool ShouldFail() => Interlocked.Decrement(ref _failuresRemaining) >= 0;
    }

    public sealed class PingHandler(Probe probe) : IntegrationEventHandler<PingIntegrationEvent>
    {
        public override Task Handle(PingIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
        {
            probe.Received.Add(integrationEvent.Payload);
            return Task.CompletedTask;
        }
    }

    public sealed class FailingPingHandler(Probe probe) : IntegrationEventHandler<PingIntegrationEvent>
    {
        public override Task Handle(PingIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
        {
            if (probe.ShouldFail())
            {
                throw new InvalidOperationException("Simulated failure.");
            }

            probe.Recovered.Add(integrationEvent);
            return Task.CompletedTask;
        }
    }

    public sealed class PongHandler(Probe probe) : IntegrationEventHandler<PongIntegrationEvent>
    {
        public override Task Handle(PongIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
        {
            probe.Pongs.Add(integrationEvent.Id);
            return Task.CompletedTask;
        }
    }

    public sealed class GatedHandler(Probe probe) : IntegrationEventHandler<GatedIntegrationEvent>
    {
        public override Task Handle(GatedIntegrationEvent integrationEvent, CancellationToken cancellationToken = default) =>
            probe.PassGateAsync(integrationEvent.Number, cancellationToken);
    }

    public async Task InitializeAsync() => _connectionString = await broker.CreateVirtualHostAsync();

    public Task DisposeAsync() => Task.CompletedTask;

    [Fact]
    public async Task RabbitMqTransport_RoutesByTopic_RetriesAndDeadLettersFailingSubscriber()
    {
        Probe probe = new() { FailuresRemaining = 5 };
        using IHost host = BuildHost(probe);
        await host.StartAsync();

        try
        {
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            EventBusDiagnostics diagnostics = host.Services.GetRequiredService<EventBusDiagnostics>();
            Assert.Equal("rabbitmq", diagnostics.TransportName);

            // Publishing returns once the broker confirms; subscribers then consume asynchronously.
            await bus.PublishAsync(new PingIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow, "hello"));
            Assert.True(await WaitUntilAsync(() => !probe.Received.IsEmpty && diagnostics.GetDeadLetters().Count == 1));
            Assert.True(await diagnostics.WaitForIdleAsync(TimeSpan.FromSeconds(10)));

            Assert.Equal(["hello"], probe.Received.ToArray());
            Assert.Empty(probe.Pongs);

            DeadLetterItem deadLetter = Assert.Single(diagnostics.GetDeadLetters());
            Assert.Equal("tests.failing-ping", deadLetter.SubscriptionName);
            Assert.Equal(2, deadLetter.Attempts);
            Assert.Equal(1u, await CountQueueAsync("tests.failing-ping.dead-letter"));

            EventBusSnapshot snapshot = await diagnostics.GetSnapshotAsync();
            Assert.Equal(1, snapshot.TotalDelivered);
            Assert.Equal(1, snapshot.TotalDeadLettered);

            probe.FailuresRemaining = 0;
            Assert.True((await diagnostics.ReplayDeadLetterAsync(deadLetter.Id)).IsSuccess);
            Assert.Empty(diagnostics.GetDeadLetters());

            await bus.PublishAsync(new PongIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow));
            Assert.True(await WaitUntilAsync(() => probe.Pongs.Count == 1));
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task CancelledConsumer_RebindsItsQueueOnceAndStopsWithTheHost()
    {
        const string queue = "tests.pong";
        Probe probe = new();
        using IHost host = BuildHost(probe);
        await host.StartAsync();
        try
        {
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            PongIntegrationEvent first = new(Guid.NewGuid(), DateTime.UtcNow);
            await bus.PublishAsync(first);
            Assert.True(await WaitUntilAsync(() => probe.Pongs.Contains(first.Id)));
            await WithChannelAsync(async channel =>
            {
                await channel.QueueDeleteAsync(queue);
                await channel.QueueDeclareAsync(queue, durable: true, exclusive: false, autoDelete: false,
                    arguments: new Dictionary<string, object?>
                    {
                        ["x-dead-letter-exchange"] = "tests.dead-letter",
                        ["x-dead-letter-routing-key"] = queue
                    });
                Assert.True(await WaitUntilAsync(async () => await channel.ConsumerCountAsync(queue) == 1));
                Assert.Equal(1u, await channel.ConsumerCountAsync("tests.ping"));
                return true;
            });

            PongIntegrationEvent second = new(Guid.NewGuid(), DateTime.UtcNow);
            await bus.PublishAsync(second);
            Assert.True(await WaitUntilAsync(() => probe.Pongs.Contains(second.Id)));
            Assert.Equal(2, probe.Pongs.Count);
        }
        finally
        {
            await host.StopAsync();
        }

        Assert.Equal(0u, await WithChannelAsync(channel => channel.ConsumerCountAsync(queue)));
    }

    [Fact]
    public async Task Publish_RequiresARouteOnlyForEventsWithSubscribers()
    {
        Probe probe = new();
        using IHost host = BuildHost(probe);
        await host.StartAsync();

        try
        {
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            await bus.PublishAsync(new UnsubscribedIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow));
            PongIntegrationEvent message = new(Guid.NewGuid(), DateTime.UtcNow);

            await WithChannelAsync(async channel =>
            {
                await channel.QueueUnbindAsync("tests.pong", "tests", "pong");
                PublishException error = await Assert.ThrowsAnyAsync<PublishException>(() => bus.PublishAsync(message));
                Assert.True(error.IsReturn);
                await channel.QueueBindAsync("tests.pong", "tests", "pong");
                return true;
            });

            await bus.PublishAsync(message);
            Assert.True(await WaitUntilAsync(() => probe.Pongs.Contains(message.Id)));
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task Redrive_MovesDeadLettersBackOnce_ToTheFailedSubscriptionOnly()
    {
        const string subscription = "tests.failing-ping";
        const string deadLetterQueue = $"{subscription}.dead-letter";
        Probe probe = new() { FailuresRemaining = int.MaxValue };
        using IHost host = BuildHost(probe);
        await host.StartAsync();

        try
        {
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            EventBusDiagnostics diagnostics = host.Services.GetRequiredService<EventBusDiagnostics>();

            PingIntegrationEvent message = new(Guid.NewGuid(), DateTime.UtcNow, "redrive me");
            using (Activity request = new Activity("request").SetIdFormat(ActivityIdFormat.W3C).Start())
            {
                await bus.PublishAsync(message);
            }

            Assert.True(await WaitUntilAsync(async () => await bus.GetDeadLetterCountAsync(subscription) == 1));
            EventBusSnapshot snapshot = await diagnostics.GetSnapshotAsync();
            Assert.Equal(1, snapshot.Subscriptions.Single(s => s.SubscriptionName == subscription).DeadLetterQueueMessages);
            Assert.Equal(0, snapshot.Subscriptions.Single(s => s.SubscriptionName == "tests.ping").DeadLetterQueueMessages);
            CapturedProperties original = await PeekAsync(deadLetterQueue);
            Assert.StartsWith("00-", original.TraceParent, StringComparison.Ordinal);

            // The handler still fails, so the message comes back, but one call moves it only once.
            Assert.Equal(1, (await diagnostics.RedriveAsync(subscription)).ValueOrThrow);
            Assert.True(await WaitUntilAsync(async () => (await diagnostics.GetSnapshotAsync()).TotalDeadLettered == 2));
            Assert.True(await WaitUntilAsync(async () => await bus.GetDeadLetterCountAsync(subscription) == 1));
            CapturedProperties redriven = await PeekAsync(deadLetterQueue);
            Assert.Equal(original, redriven);
            Assert.Equal(message.Id.ToString(), redriven.MessageId);

            probe.FailuresRemaining = 0;
            Assert.Equal(1, (await diagnostics.RedriveAsync(subscription)).ValueOrThrow);
            Assert.True(await WaitUntilAsync(() => !probe.Recovered.IsEmpty));
            Assert.True(await diagnostics.WaitForIdleAsync(TimeSpan.FromSeconds(10)));

            Assert.Equal([message], probe.Recovered.ToArray());
            Assert.Equal(["redrive me"], probe.Received.ToArray());
            Assert.Empty(diagnostics.GetDeadLetters());
            Assert.Equal(0, await bus.GetDeadLetterCountAsync(subscription));
            Assert.Equal(0, (await diagnostics.RedriveAsync(subscription)).ValueOrThrow);
            Assert.Equal(ErrorType.NotFound, (await diagnostics.RedriveAsync("tests.unknown")).Error.Type);
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task Redrive_WhenTheSubscriptionQueueIsMissing_FailsAndKeepsTheDeadLetter()
    {
        const string subscription = "tests.failing-ping";
        Probe probe = new() { FailuresRemaining = int.MaxValue };
        using IHost host = BuildHost(probe);
        await host.StartAsync();

        try
        {
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            await bus.PublishAsync(new PingIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow, "keep me"));
            Assert.True(await WaitUntilAsync(async () => await bus.GetDeadLetterCountAsync(subscription) == 1));

            await WithChannelAsync(channel => channel.QueueDeleteAsync(subscription));
            Assert.Equal(ErrorType.Unavailable, (await bus.RedriveAsync(subscription)).Error.Type);
            Assert.Equal(1, await bus.GetDeadLetterCountAsync(subscription));
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task Redrive_WhenTheQueueDisappearsAfterThePassiveCheck_KeepsTheDeadLetter()
    {
        const string subscription = "tests.failing-ping";
        Probe probe = new() { FailuresRemaining = int.MaxValue };
        using IHost host = BuildHost(probe);
        await host.StartAsync();
        try
        {
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            using Activity request = new Activity("request").SetIdFormat(ActivityIdFormat.W3C).Start();
            PingIntegrationEvent message = new(Guid.NewGuid(), DateTime.UtcNow, "keep me");
            await bus.PublishAsync(message);
            Assert.True(await WaitUntilAsync(async () => await bus.GetDeadLetterCountAsync(subscription) == 1));

            // Pause the client just before it sends the copy, after it has read the original.
            TaskCompletionSource publishing = new(TaskCreationOptions.RunContinuationsAsynchronously);
            using ManualResetEventSlim resume = new();
            using ActivityListener listener = new()
            {
                ShouldListenTo = source => source.Name == "RabbitMQ.Client.Publisher",
                Sample = (ref ActivityCreationOptions<ActivityContext> options) =>
                    options.Parent.TraceId == request.TraceId ? ActivitySamplingResult.AllData : ActivitySamplingResult.None,
                ActivityStarted = _ =>
                {
                    publishing.TrySetResult();
                    resume.Wait(TimeSpan.FromSeconds(15));
                }
            };
            ActivitySource.AddActivityListener(listener);
            Task<Result<int>> redrive = bus.RedriveAsync(subscription);
            try
            {
                await publishing.Task.WaitAsync(TimeSpan.FromSeconds(10));
                await WithChannelAsync(channel => channel.QueueDeleteAsync(subscription));
            }
            finally
            {
                resume.Set();
            }

            Assert.Equal(ErrorType.Unavailable, (await redrive).Error.Type);
            Assert.True(await WaitUntilAsync(async () => await bus.GetDeadLetterCountAsync(subscription) == 1));
            Assert.Equal(message.Id.ToString(), (await PeekAsync($"{subscription}.dead-letter")).MessageId);
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task RabbitMqTransport_HandlesUpToConsumerConcurrencyDeliveriesOfOneQueueAtTheSameTime()
    {
        const int concurrency = 4;
        const int messages = concurrency + 2;
        Probe probe = new();
        using IHost host = BuildHost(probe, concurrency);
        await host.StartAsync();

        try
        {
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            EventBusDiagnostics diagnostics = host.Services.GetRequiredService<EventBusDiagnostics>();

            // Concurrent publishers share the transport, like the outbox workers of several modules do.
            await Task.WhenAll(Enumerable.Range(0, messages).Select(number =>
                bus.PublishAsync(new GatedIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow, number))));

            // The gate is closed: the prefetch lets exactly `concurrency` deliveries in, the rest wait in the queue.
            Assert.True(await WaitUntilAsync(() => probe.InsideGate == concurrency));
            Assert.Equal((uint)(messages - concurrency), await CountQueueAsync("tests.gated"));
            Assert.Equal(messages, await bus.GetPendingCountAsync("tests.gated"));
            Assert.Equal(concurrency, probe.InsideGate);

            probe.OpenGate();
            Assert.True(await WaitUntilAsync(() => probe.Gated.Count == messages));
            Assert.True(await diagnostics.WaitForIdleAsync(TimeSpan.FromSeconds(10)));

            Assert.Equal(Enumerable.Range(0, messages), probe.Gated.Order());
            Assert.Equal(concurrency, probe.MaxInsideGate);
            Assert.Equal(0, await bus.GetPendingCountAsync("tests.gated"));
            Assert.Empty(diagnostics.GetDeadLetters());
            Assert.Equal(messages, (await diagnostics.GetSnapshotAsync()).TotalDelivered);
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task Stop_LeavesADeliveryInFlightInTheQueue_ForTheNextProcess()
    {
        const string subscription = "tests.gated";
        Probe stopped = new();
        using (IHost host = BuildHost(stopped))
        {
            await host.StartAsync();
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            await bus.PublishAsync(new GatedIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow, 7));
            Assert.True(await WaitUntilAsync(() => stopped.InsideGate == 1));

            await host.StopAsync();
            Assert.Empty(host.Services.GetRequiredService<EventBusDiagnostics>().GetDeadLetters());
        }

        // The handler was cancelled before it finished, so the message was neither acked nor dead-lettered.
        Assert.Empty(stopped.Gated);
        Assert.True(await WaitUntilAsync(async () => await CountQueueAsync(subscription) == 1));

        Probe next = new();
        next.OpenGate();
        using IHost nextHost = BuildHost(next);
        await nextHost.StartAsync();
        try
        {
            Assert.True(await WaitUntilAsync(() => !next.Gated.IsEmpty));
            Assert.True(await nextHost.Services.GetRequiredService<EventBusDiagnostics>().WaitForIdleAsync(TimeSpan.FromSeconds(10)));
            Assert.Equal([7], next.Gated.ToArray());
            Assert.Equal(0u, await CountQueueAsync(subscription));
        }
        finally
        {
            await nextHost.StopAsync();
        }
    }

    [Fact]
    public async Task LostConnection_IsRecovered_AndTheDeliveryItCutOffIsHandledAgain()
    {
        const string subscription = "tests.gated";
        Probe probe = new();
        using IHost host = BuildHost(probe);
        await host.StartAsync();

        try
        {
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            await bus.PublishAsync(new GatedIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow, 1));
            Assert.True(await WaitUntilAsync(() => probe.InsideGate == 1));

            string virtualHost = new Uri(_connectionString).AbsolutePath.TrimStart('/');
            Assert.Equal(0, (await broker.Container.ExecAsync(
                ["rabbitmqctl", "close_all_connections", "--vhost", virtualHost, "test"])).ExitCode);

            // The handler finishes, but its delivery can no longer be acked, so the broker hands the message out again.
            probe.OpenGate();
            Assert.True(await WaitUntilAsync(() => probe.Gated.Count == 2));

            // The same bus publishes and consumes over the new connection.
            Assert.True(await WaitUntilAsync(async () =>
            {
                try
                {
                    await bus.PublishAsync(new PongIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow));
                    return true;
                }
                catch (Exception ex) when (ex is RabbitMQ.Client.Exceptions.RabbitMQClientException)
                {
                    // Still recovering. The outbox retries a failed publish in the same way.
                    return false;
                }
            }));
            Assert.True(await WaitUntilAsync(() => !probe.Pongs.IsEmpty));

            EventBusDiagnostics diagnostics = host.Services.GetRequiredService<EventBusDiagnostics>();
            Assert.True(await diagnostics.WaitForIdleAsync(TimeSpan.FromSeconds(10)));
            Assert.Equal([1, 1], probe.Gated.ToArray());
            Assert.Single(probe.Pongs);
            Assert.Empty(diagnostics.GetDeadLetters());
            Assert.Equal(0, await bus.GetPendingCountAsync(subscription));
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task AnUnreadableMessage_IsDeadLettered_WithoutReachingTheHandler()
    {
        Probe probe = new();
        using IHost host = BuildHost(probe);
        await host.StartAsync();

        try
        {
            // Publishing waits for the topology, so the queues exist from here on.
            await host.Services.GetRequiredService<IEventBus>().PublishAsync(new PingIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow, "ready"));
            await WithChannelAsync(async channel =>
            {
                await channel.BasicPublishAsync("tests", "pong", "not json"u8.ToArray());
                return true;
            });
            Assert.True(await WaitUntilAsync(async () => await CountQueueAsync("tests.pong.dead-letter") == 1));
            Assert.Empty(probe.Pongs);
        }
        finally
        {
            await host.StopAsync();
        }
    }

    private sealed record CapturedProperties(
        string? MessageId,
        string? Type,
        string? ContentType,
        DeliveryModes DeliveryMode,
        AmqpTimestamp Timestamp,
        string Body,
        string TraceParent);

    /// <summary>Reads the queue's only message; closing the channel without an ack puts it back.</summary>
    private Task<CapturedProperties> PeekAsync(string queue) =>
        WithChannelAsync(async channel =>
        {
            BasicGetResult message = (await channel.BasicGetAsync(queue, autoAck: false))!;
            IReadOnlyBasicProperties properties = message.BasicProperties;
            return new CapturedProperties(
                properties.MessageId,
                properties.Type,
                properties.ContentType,
                properties.DeliveryMode,
                properties.Timestamp,
                Encoding.UTF8.GetString(message.Body.Span),
                Encoding.UTF8.GetString((byte[])properties.Headers!["traceparent"]!));
        });

    private Task<uint> CountQueueAsync(string queue) => WithChannelAsync(channel => channel.MessageCountAsync(queue));

    private async Task<T> WithChannelAsync<T>(Func<IChannel, Task<T>> action)
    {
        ConnectionFactory factory = new() { Uri = new Uri(_connectionString) };
        await using IConnection connection = await factory.CreateConnectionAsync();
        await using IChannel channel = await connection.CreateChannelAsync();
        return await action(channel);
    }

    [Fact]
    public async Task WaitUntil_DoesNotRepeatASuccessfulProbe()
    {
        int calls = 0;
        Assert.True(await WaitUntilAsync(() => ++calls == 1));
        Assert.Equal(1, calls);
    }

    private static Task<bool> WaitUntilAsync(Func<bool> condition) => WaitUntilAsync(() => Task.FromResult(condition()));

    private static async Task<bool> WaitUntilAsync(Func<Task<bool>> condition)
    {
        for (int i = 0; i < 200; i++)
        {
            if (await condition())
            {
                return true;
            }

            await Task.Delay(50);
        }

        return await condition();
    }

    private IHost BuildHost(Probe probe, int? consumerConcurrency = null)
    {
        ConfigurationBuilder configuration = new();
        configuration.AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["EventBus:Transport"] = "RabbitMq",
            ["EventBus:RabbitMq:ConnectionString"] = _connectionString,
            ["EventBus:RabbitMq:Exchange"] = "tests",
            ["EventBus:MaxDeliveryAttempts"] = "2",
            ["EventBus:InitialRetryDelayMs"] = "10",
            ["EventBus:ConsumerConcurrency"] = consumerConcurrency?.ToString(System.Globalization.CultureInfo.InvariantCulture)
        });

        HostApplicationBuilder builder = Host.CreateEmptyApplicationBuilder(new HostApplicationBuilderSettings());
        builder.Logging.ClearProviders();
        builder.Services.AddSingleton(probe);
        builder.Services.AddScoped<PingHandler>();
        builder.Services.AddScoped<FailingPingHandler>();
        builder.Services.AddScoped<PongHandler>();
        builder.Services.AddScoped<GatedHandler>();
        builder.Services.AddSingleton(EventBusSubscription.Create<PingIntegrationEvent, PingHandler>("tests.ping"));
        builder.Services.AddSingleton(EventBusSubscription.Create<PingIntegrationEvent, FailingPingHandler>("tests.failing-ping"));
        builder.Services.AddSingleton(EventBusSubscription.Create<PongIntegrationEvent, PongHandler>("tests.pong"));
        builder.Services.AddSingleton(EventBusSubscription.Create<GatedIntegrationEvent, GatedHandler>("tests.gated"));
        builder.Services.AddEventBus(configuration.Build());
        return builder.Build();
    }
}
