using System.Collections.Concurrent;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using ModularMonolith.Common.EventBus;
using RabbitMQ.Client;
using Testcontainers.RabbitMq;
using Xunit;

namespace ModularMonolith.IntegrationTests;

/// <summary>Exercises the RabbitMQ transport against a real broker: topic routing, retries and the dead-letter queue.</summary>
public sealed class RabbitMqEventBusTests : IAsyncLifetime
{
    private readonly RabbitMqContainer _rabbitMq = new RabbitMqBuilder("rabbitmq:4-management-alpine").Build();

    public sealed record PingIntegrationEvent(Guid Id, DateTime OccurredOnUtc, string Payload)
        : IntegrationEvent(Id, OccurredOnUtc);

    public sealed record PongIntegrationEvent(Guid Id, DateTime OccurredOnUtc)
        : IntegrationEvent(Id, OccurredOnUtc);

    public sealed class Probe
    {
        public ConcurrentBag<string> Received { get; } = [];

        public ConcurrentBag<Guid> Pongs { get; } = [];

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
        public override Task Handle(PingIntegrationEvent integrationEvent, CancellationToken cancellationToken = default) =>
            probe.ShouldFail()
                ? throw new InvalidOperationException("Simulated failure.")
                : Task.CompletedTask;
    }

    public sealed class PongHandler(Probe probe) : IntegrationEventHandler<PongIntegrationEvent>
    {
        public override Task Handle(PongIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
        {
            probe.Pongs.Add(integrationEvent.Id);
            return Task.CompletedTask;
        }
    }

    public Task InitializeAsync() => _rabbitMq.StartAsync();

    public Task DisposeAsync() => _rabbitMq.DisposeAsync().AsTask();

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
            Assert.True(await diagnostics.ReplayDeadLetterAsync(deadLetter.Id));
            Assert.Empty(diagnostics.GetDeadLetters());

            await bus.PublishAsync(new PongIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow));
            Assert.True(await WaitUntilAsync(() => probe.Pongs.Count == 1));
        }
        finally
        {
            await host.StopAsync();
        }
    }

    private async Task<uint> CountQueueAsync(string queue)
    {
        ConnectionFactory factory = new() { Uri = new Uri(_rabbitMq.GetConnectionString()) };
        await using IConnection connection = await factory.CreateConnectionAsync();
        await using IChannel channel = await connection.CreateChannelAsync();
        return await channel.MessageCountAsync(queue);
    }

    private static async Task<bool> WaitUntilAsync(Func<bool> condition)
    {
        for (int i = 0; i < 200 && !condition(); i++)
        {
            await Task.Delay(50);
        }

        return condition();
    }

    private IHost BuildHost(Probe probe)
    {
        ConfigurationBuilder configuration = new();
        configuration.AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["EventBus:Transport"] = "RabbitMq",
            ["EventBus:RabbitMq:ConnectionString"] = _rabbitMq.GetConnectionString(),
            ["EventBus:RabbitMq:Exchange"] = "tests",
            ["EventBus:MaxDeliveryAttempts"] = "2",
            ["EventBus:InitialRetryDelayMs"] = "10"
        });

        HostApplicationBuilder builder = Host.CreateEmptyApplicationBuilder(new HostApplicationBuilderSettings());
        builder.Logging.ClearProviders();
        builder.Services.AddSingleton(probe);
        builder.Services.AddScoped<PingHandler>();
        builder.Services.AddScoped<FailingPingHandler>();
        builder.Services.AddScoped<PongHandler>();
        builder.Services.AddSingleton(EventBusSubscription.Create<PingIntegrationEvent, PingHandler>("tests.ping"));
        builder.Services.AddSingleton(EventBusSubscription.Create<PingIntegrationEvent, FailingPingHandler>("tests.failing-ping"));
        builder.Services.AddSingleton(EventBusSubscription.Create<PongIntegrationEvent, PongHandler>("tests.pong"));
        builder.Services.AddEventBus(configuration.Build());
        return builder.Build();
    }
}
