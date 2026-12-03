using System.Collections.Concurrent;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Orbit.Common.Application.EventBus;
using Orbit.Common.EventBus;
using Xunit;

namespace Orbit.UnitTests.EventBus;

public sealed class ChannelEventBusPubSubTests
{
    public sealed record AlphaTopicIntegrationEvent(Guid Id, DateTime OccurredOnUtc, string Payload)
        : IntegrationEvent(Id, OccurredOnUtc);

    public sealed record BetaTopicIntegrationEvent(Guid Id, DateTime OccurredOnUtc, int Value)
        : IntegrationEvent(Id, OccurredOnUtc);

    public sealed record UnsubscribedTopicIntegrationEvent(Guid Id, DateTime OccurredOnUtc)
        : IntegrationEvent(Id, OccurredOnUtc);

    private sealed class SubscriberProbeState
    {
        public ConcurrentBag<string> AlphaConsumerOneMessages { get; } = [];
        public ConcurrentBag<string> AlphaConsumerTwoMessages { get; } = [];
        public ConcurrentBag<int> BetaConsumerMessages { get; } = [];
        public int FlakyThrowRemaining;
        public ConcurrentBag<string> FlakyRecoveredMessages { get; } = [];
    }

    private sealed class AlphaConsumerOne(SubscriberProbeState state)
        : IntegrationEventHandler<AlphaTopicIntegrationEvent>
    {
        public override Task Handle(AlphaTopicIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
        {
            state.AlphaConsumerOneMessages.Add(integrationEvent.Payload);
            return Task.CompletedTask;
        }
    }

    private sealed class AlphaConsumerTwo(SubscriberProbeState state)
        : IntegrationEventHandler<AlphaTopicIntegrationEvent>
    {
        public override Task Handle(AlphaTopicIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
        {
            state.AlphaConsumerTwoMessages.Add(integrationEvent.Payload);
            return Task.CompletedTask;
        }
    }

    private sealed class BetaConsumer(SubscriberProbeState state)
        : IntegrationEventHandler<BetaTopicIntegrationEvent>
    {
        public override Task Handle(BetaTopicIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
        {
            state.BetaConsumerMessages.Add(integrationEvent.Value);
            return Task.CompletedTask;
        }
    }

    private sealed class FlakyAlphaConsumer(SubscriberProbeState state)
        : IntegrationEventHandler<AlphaTopicIntegrationEvent>
    {
        public override Task Handle(AlphaTopicIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
        {
            if (Interlocked.Decrement(ref state.FlakyThrowRemaining) >= 0)
            {
                throw new InvalidOperationException("Simulated downstream transient failure.");
            }

            state.FlakyRecoveredMessages.Add(integrationEvent.Payload);
            return Task.CompletedTask;
        }
    }

    [Fact]
    public async Task PublishAsync_RoutesStrictlyByTopicToSubscribedChannels_NeverFanOutToUnrelatedSubscribers()
    {
        SubscriberProbeState state = new();
        using IHost host = BuildTestHost(state, includeFlakyConsumer: false, maxDeliveryAttempts: 2);
        await host.StartAsync();

        try
        {
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            IEventBusDiagnostics diagnostics = host.Services.GetRequiredService<IEventBusDiagnostics>();

            // Publish an unsubscribed event (0 channel writes) + an Alpha event (2 subscribers, Beta untouched)
            await bus.PublishAsync(new UnsubscribedTopicIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow));
            await bus.PublishAsync(new AlphaTopicIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow, "order-42"));

            bool idle = await diagnostics.WaitForIdleAsync(TimeSpan.FromSeconds(5));
            Assert.True(idle);

            Assert.Equal(["order-42"], state.AlphaConsumerOneMessages.ToArray());
            Assert.Equal(["order-42"], state.AlphaConsumerTwoMessages.ToArray());
            Assert.Empty(state.BetaConsumerMessages);

            EventBusDiagnosticsSnapshot snapshot = diagnostics.GetSnapshot();
            Assert.Equal(2, snapshot.TotalPublished);
            Assert.Equal(2, snapshot.TotalDelivered);

            TopicSubscriptionTelemetry betaTelemetry =
                snapshot.Subscriptions.Single(s => s.SubscriptionName == "beta.consumer");
            Assert.Equal(0, betaTelemetry.DeliveredCount);
            Assert.Equal(0, betaTelemetry.PendingMessages);
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task FailingSubscriber_IsolatesRetriesAndDeadLettering_WithoutReinvokingHealthySiblingSubscriber()
    {
        SubscriberProbeState state = new() { FlakyThrowRemaining = 2 };
        using IHost host = BuildTestHost(state, includeFlakyConsumer: true, maxDeliveryAttempts: 2);
        await host.StartAsync();

        try
        {
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            IEventBusDiagnostics diagnostics = host.Services.GetRequiredService<IEventBusDiagnostics>();

            await bus.PublishAsync(new AlphaTopicIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow, "critical-event"));

            bool idle = await diagnostics.WaitForIdleAsync(TimeSpan.FromSeconds(5));
            Assert.True(idle);

            // Healthy sibling subscribers ran ONCE and were unaffected by FlakyAlphaConsumer's 2 failures!
            Assert.Single(state.AlphaConsumerOneMessages);
            Assert.Single(state.AlphaConsumerTwoMessages);
            Assert.Empty(state.FlakyRecoveredMessages);

            EventBusDiagnosticsSnapshot snapshotAfterFailure = diagnostics.GetSnapshot();
            DeadLetterItem deadLetter = Assert.Single(snapshotAfterFailure.DeadLetters);
            Assert.Equal("alpha.flaky", deadLetter.SubscriptionName);
            Assert.Equal(2, deadLetter.Attempts);

            // Now replay the dead-lettered message (FlakyThrowRemaining is now 0, so replay succeeds!)
            bool replayed = await diagnostics.ReplayDeadLetterAsync(deadLetter.Id);
            Assert.True(replayed);

            Assert.True(await diagnostics.WaitForIdleAsync(TimeSpan.FromSeconds(5)));

            Assert.Equal(["critical-event"], state.FlakyRecoveredMessages.ToArray());
            Assert.Single(state.AlphaConsumerOneMessages);
            Assert.Empty(diagnostics.GetSnapshot().DeadLetters);
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task PluggableWireBrokerTransport_SerializesUtf8JsonAndReplaysDeadLetters_WithoutModuleChanges()
    {
        SubscriberProbeState state = new() { FlakyThrowRemaining = 2 };
        using IHost host = BuildTestHost(
            state,
            includeFlakyConsumer: true,
            maxDeliveryAttempts: 2,
            transportMode: "WireBroker");
        await host.StartAsync();

        try
        {
            IEventBus bus = host.Services.GetRequiredService<IEventBus>();
            IEventBusDiagnostics diagnostics = host.Services.GetRequiredService<IEventBusDiagnostics>();

            Assert.Equal("orbit.wire-broker", diagnostics.TransportName);

            await bus.PublishAsync(new AlphaTopicIntegrationEvent(Guid.NewGuid(), DateTime.UtcNow, "wire-payload-99"));

            Assert.True(await diagnostics.WaitForIdleAsync(TimeSpan.FromSeconds(5)));

            Assert.Equal(["wire-payload-99"], state.AlphaConsumerOneMessages.ToArray());
            Assert.Equal(["wire-payload-99"], state.AlphaConsumerTwoMessages.ToArray());
            Assert.Empty(state.BetaConsumerMessages);
            Assert.Empty(state.FlakyRecoveredMessages);

            DeadLetterItem deadLetter = Assert.Single(diagnostics.GetSnapshot().DeadLetters);
            Assert.True(await diagnostics.ReplayDeadLetterAsync(deadLetter.Id));
            Assert.True(await diagnostics.WaitForIdleAsync(TimeSpan.FromSeconds(5)));

            Assert.Equal(["wire-payload-99"], state.FlakyRecoveredMessages.ToArray());
            Assert.Empty(diagnostics.GetSnapshot().DeadLetters);
        }
        finally
        {
            await host.StopAsync();
        }
    }

    private static IHost BuildTestHost(
        SubscriberProbeState state,
        bool includeFlakyConsumer,
        int maxDeliveryAttempts,
        string transportMode = "Channels")
    {
        ConfigurationBuilder configBuilder = new();
        configBuilder.AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["EventBus:Transport"] = transportMode,
            ["EventBus:ChannelCapacity"] = "64",
            ["EventBus:MaxDeliveryAttempts"] = maxDeliveryAttempts.ToString(System.Globalization.CultureInfo.InvariantCulture),
            ["EventBus:InitialRetryDelayMs"] = "15"
        });
        IConfiguration configuration = configBuilder.Build();

        HostApplicationBuilder builder = Host.CreateEmptyApplicationBuilder(new HostApplicationBuilderSettings());
        builder.Logging.ClearProviders();

        builder.Services.AddSingleton(state);
        builder.Services.AddScoped<AlphaConsumerOne>();
        builder.Services.AddScoped<AlphaConsumerTwo>();
        builder.Services.AddScoped<BetaConsumer>();
        builder.Services.AddScoped<FlakyAlphaConsumer>();

        builder.Services.AddSingleton<IEventBusSubscriptionConfigurator>(
            new InlineConfigurator(registrar =>
            {
                registrar.Subscribe<AlphaTopicIntegrationEvent, AlphaConsumerOne>("alpha.one");
                registrar.Subscribe<AlphaTopicIntegrationEvent, AlphaConsumerTwo>("alpha.two");
                registrar.Subscribe<BetaTopicIntegrationEvent, BetaConsumer>("beta.consumer");

                if (includeFlakyConsumer)
                {
                    registrar.Subscribe<AlphaTopicIntegrationEvent, FlakyAlphaConsumer>("alpha.flaky");
                }
            }));

        builder.Services.AddOrbitEventBus(configuration);
        return builder.Build();
    }

    private sealed class InlineConfigurator(Action<ISubscriptionRegistrar> configure)
        : IEventBusSubscriptionConfigurator
    {
        public void Configure(ISubscriptionRegistrar registrar) => configure(registrar);
    }
}
