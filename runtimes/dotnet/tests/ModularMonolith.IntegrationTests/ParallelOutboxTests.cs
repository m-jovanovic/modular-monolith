using System.Collections.Concurrent;
using System.Diagnostics.Metrics;
using Dapper;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using ModularMonolith.Common;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Common.Inbox;
using ModularMonolith.Common.Outbox;
using Npgsql;
using Testcontainers.PostgreSql;
using Xunit;

namespace ModularMonolith.IntegrationTests;

/// <summary>
/// Runs the real outbox workers, in-memory event bus and inbox of one small module (schema <c>relay</c>) against
/// PostgreSQL: several workers dispatch every message exactly once, and one worker with one consumer keeps the
/// outbox order. A message that uses up its attempts is parked until an operator retries it.
/// </summary>
public sealed class ParallelOutboxTests : IAsyncLifetime
{
    private static readonly TimeSpan TestTimeout = TimeSpan.FromSeconds(60);

    private readonly PostgreSqlContainer _postgres = new PostgreSqlBuilder("postgres:18-alpine")
        .WithCommand("-c", "fsync=off", "-c", "synchronous_commit=off", "-c", "full_page_writes=off")
        .Build();

    public sealed class RelayDbContext(DbContextOptions<RelayDbContext> options) : DbContext(options)
    {
        protected override void OnModelCreating(ModelBuilder modelBuilder)
        {
            modelBuilder.HasDefaultSchema("relay");
            modelBuilder.ApplyConfiguration(new OutboxMessageConfiguration());
            modelBuilder.ApplyConfiguration(new OutboxMessageConsumerConfiguration());
            modelBuilder.ApplyConfiguration(new InboxMessageConfiguration());
            modelBuilder.ApplyConfiguration(new InboxMessageConsumerConfiguration());
        }
    }

    public sealed record RelayedDomainEvent(Guid Id, DateTime OccurredOnUtc, int Sequence) : DomainEvent(Id, OccurredOnUtc);

    public sealed record RelayedIntegrationEvent(Guid Id, DateTime OccurredOnUtc, int Sequence) : IntegrationEvent(Id, OccurredOnUtc);

    public sealed record PoisonDomainEvent(Guid Id, DateTime OccurredOnUtc) : DomainEvent(Id, OccurredOnUtc);

    private sealed class Relay : Entity
    {
        public void EmitPoison(Guid id) => Raise(new PoisonDomainEvent(id, DateTime.UtcNow));

        public void EmitPoisonBeforePeer(Guid id, DateTime now)
        {
            Raise(new PoisonDomainEvent(id, now.AddSeconds(-29)));
            Raise(new RelayedDomainEvent(Guid.CreateVersion7(), now.AddSeconds(-28), 0));
        }

        public void Emit(int count)
        {
            DateTime start = DateTime.UtcNow.AddMinutes(-1);
            for (int sequence = 0; sequence < count; sequence++)
            {
                // Distinct, increasing timestamps: the claim orders by occurred_on_utc.
                Raise(new RelayedDomainEvent(Guid.CreateVersion7(), start.AddMilliseconds(sequence), sequence));
            }
        }
    }

    public sealed class Probe(int expected, bool requireOverlap)
    {
        private readonly TaskCompletionSource _overlap = new(TaskCreationOptions.RunContinuationsAsynchronously);
        private readonly TaskCompletionSource _allConsumed = new(TaskCreationOptions.RunContinuationsAsynchronously);
        private int _dispatching;
        private int _maxDispatching;

        public ConcurrentDictionary<int, int> Dispatched { get; } = new();

        public ConcurrentQueue<int> Consumed { get; } = new();

        /// <summary>Runs before a message is relayed, with its sequence and how often it was dispatched.</summary>
        public Func<int, int, Task> BeforeRelay { get; init; } = (_, _) => Task.CompletedTask;

        public int MaxDispatching => Volatile.Read(ref _maxDispatching);

        public Task AllConsumed => _allConsumed.Task.WaitAsync(TestTimeout);

        /// <summary>
        /// With one consumer a worker dispatches its batch one message at a time, so two dispatches at the same
        /// time are two workers. When an overlap is required, every dispatch waits here until one has been seen.
        /// </summary>
        public async Task DispatchAsync(int sequence, CancellationToken cancellationToken)
        {
            if (sequence < 0)
            {
                throw new InvalidOperationException("x\0" + new string('a', 1997) + "\U0001F600tail");
            }

            int dispatching = Interlocked.Increment(ref _dispatching);
            InterlockedMax(ref _maxDispatching, dispatching);
            try
            {
                int call = Dispatched.AddOrUpdate(sequence, 1, (_, count) => count + 1);
                await BeforeRelay(sequence, call);
                if (dispatching > 1)
                {
                    _overlap.TrySetResult();
                }

                if (requireOverlap)
                {
                    await _overlap.Task.WaitAsync(TestTimeout, cancellationToken);
                }
            }
            finally
            {
                Interlocked.Decrement(ref _dispatching);
            }
        }

        public void Consume(int sequence)
        {
            Consumed.Enqueue(sequence);
            if (Consumed.Count == expected)
            {
                _allConsumed.TrySetResult();
            }
        }

        private static void InterlockedMax(ref int target, int value)
        {
            int current;
            while ((current = Volatile.Read(ref target)) < value && Interlocked.CompareExchange(ref target, value, current) != current)
            {
                // Another dispatch raised the maximum first; compare again.
            }
        }
    }

    public sealed class RelayedDomainEventHandler(Probe probe, IEventBus eventBus) : DomainEventHandler<RelayedDomainEvent>
    {
        public override async Task Handle(RelayedDomainEvent domainEvent, CancellationToken cancellationToken = default)
        {
            await probe.DispatchAsync(domainEvent.Sequence, cancellationToken);
            await eventBus.PublishAsync(
                new RelayedIntegrationEvent(domainEvent.Id, domainEvent.OccurredOnUtc, domainEvent.Sequence),
                cancellationToken);
        }
    }

    public sealed class RelayedIntegrationEventHandler(Probe probe) : IntegrationEventHandler<RelayedIntegrationEvent>
    {
        public override Task Handle(RelayedIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
        {
            probe.Consume(integrationEvent.Sequence);
            return Task.CompletedTask;
        }
    }

    /// <summary>One handler succeeds at once, the other fails until the test repairs it.</summary>
    public sealed class PoisonState
    {
        private int _healthyCalls;
        private int _brokenCalls;
        private volatile bool _repaired;

        public int HealthyCalls => Volatile.Read(ref _healthyCalls);

        public int BrokenCalls => Volatile.Read(ref _brokenCalls);

        public void Repair() => _repaired = true;

        public void HandleHealthy() => Interlocked.Increment(ref _healthyCalls);

        public void HandleBroken()
        {
            Interlocked.Increment(ref _brokenCalls);
            if (!_repaired)
            {
                throw new InvalidOperationException("Still broken.");
            }
        }
    }

    public sealed class HealthyPoisonHandler(PoisonState state) : DomainEventHandler<PoisonDomainEvent>
    {
        public override Task Handle(PoisonDomainEvent domainEvent, CancellationToken cancellationToken = default)
        {
            state.HandleHealthy();
            return Task.CompletedTask;
        }
    }

    public sealed class BrokenPoisonHandler(PoisonState state) : DomainEventHandler<PoisonDomainEvent>
    {
        public override Task Handle(PoisonDomainEvent domainEvent, CancellationToken cancellationToken = default)
        {
            state.HandleBroken();
            return Task.CompletedTask;
        }
    }

    public Task InitializeAsync() => _postgres.StartAsync();

    public Task DisposeAsync() => _postgres.DisposeAsync().AsTask();

    [Fact]
    public async Task FailureText_FitsTheErrorColumnWithoutBreakingTheBatch()
    {
        using IHost host = await StartHostAsync(new Probe(1, requireOverlap: false), 1, 1);
        try
        {
            await using NpgsqlConnection connection = await host.Services.GetRequiredService<NpgsqlDataSource>().OpenConnectionAsync();
            Guid id = Guid.NewGuid();
            await connection.ExecuteAsync(
                """
                INSERT INTO relay.outbox_messages (id, type, content, occurred_on_utc)
                VALUES (@id, 'RelayedDomainEvent.v1', '{"sequence":-1}', now())
                """, new { id });
            await EmitAsync(host, 1);
            using CancellationTokenSource timeout = new(TestTimeout);
            string? error;
            while ((error = await connection.ExecuteScalarAsync<string>(
                "SELECT error FROM relay.outbox_messages WHERE id = @id", new { id })) is null)
            {
                await Task.Delay(20, timeout.Token);
            }

            Assert.DoesNotContain('\0', error);
            Assert.EndsWith("\U0001F600", error, StringComparison.Ordinal);
            await host.Services.GetRequiredService<Probe>().AllConsumed;
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task SeveralWorkers_DispatchEveryMessageExactlyOnce_WithAtLeastTwoInFlightAtTheSameTime()
    {
        const int messages = 200;
        Probe probe = new(messages, requireOverlap: true);
        using IHost host = await StartHostAsync(probe, outboxWorkers: 4, consumerConcurrency: 1);

        try
        {
            await EmitAsync(host, messages);
            await probe.AllConsumed;
            await WaitForEmptyOutboxAsync(host);

            Assert.True(probe.MaxDispatching >= 2);
            Assert.Equal(Enumerable.Range(0, messages), probe.Dispatched.Keys.Order());
            Assert.All(probe.Dispatched.Values, count => Assert.Equal(1, count));
            Assert.Equal(Enumerable.Range(0, messages), probe.Consumed.Order());

            await using NpgsqlConnection connection = await host.Services.GetRequiredService<NpgsqlDataSource>().OpenConnectionAsync();
            Assert.Equal(messages, await connection.ExecuteScalarAsync<int>(
                "SELECT COUNT(*) FROM relay.outbox_messages WHERE processed_on_utc IS NOT NULL AND attempt_count = 0"));
            Assert.Equal(messages, await connection.ExecuteScalarAsync<int>("SELECT COUNT(*) FROM relay.outbox_message_consumers"));
            Assert.Equal(messages, await connection.ExecuteScalarAsync<int>("SELECT COUNT(*) FROM relay.inbox_message_consumers"));
            Assert.Empty(host.Services.GetRequiredService<EventBusDiagnostics>().GetDeadLetters());
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task OneWorker_DispatchesSeveralMessagesAtOnce_ButNeverMoreThanTheConsumers()
    {
        const int messages = 60;
        const int consumers = 3;
        Probe probe = new(messages, requireOverlap: true);
        using IHost host = await StartHostAsync(probe, outboxWorkers: 1, consumerConcurrency: consumers);

        try
        {
            await EmitAsync(host, messages);
            await probe.AllConsumed;
            await WaitForEmptyOutboxAsync(host);

            Assert.InRange(probe.MaxDispatching, 2, consumers);
            Assert.Equal(Enumerable.Range(0, messages), probe.Dispatched.Keys.Order());
            Assert.All(probe.Dispatched.Values, count => Assert.Equal(1, count));
            Assert.Equal(Enumerable.Range(0, messages), probe.Consumed.Order());
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task SlowMessages_DoNotHoldUpTheOutbox_AndFinishOnTheirOwn()
    {
        const int messages = 60;
        const int slow = 2; // They take every slot of the only worker.
        const int failing = 1;
        TaskCompletionSource release = new(TaskCreationOptions.RunContinuationsAsynchronously);
        Probe probe = new(messages, requireOverlap: false)
        {
            BeforeRelay = async (sequence, call) =>
            {
                if (sequence < slow && call == 1)
                {
                    await release.Task;
                    if (sequence == failing)
                    {
                        throw new InvalidOperationException("Slow and failing.");
                    }
                }
            }
        };
        using IHost host = await StartHostAsync(probe, outboxWorkers: 1, consumerConcurrency: slow);

        try
        {
            await EmitAsync(host, messages);
            await using NpgsqlConnection connection = await host.Services.GetRequiredService<NpgsqlDataSource>().OpenConnectionAsync();
            using CancellationTokenSource timeout = new(TestTimeout);
            while (await connection.ExecuteScalarAsync<int>(
                "SELECT COUNT(*) FROM relay.outbox_messages WHERE processed_on_utc IS NOT NULL") < messages - slow)
            {
                await Task.Delay(20, timeout.Token);
            }

            // They are not done and have not failed, and no other worker claims them meanwhile.
            Assert.Equal(slow, await connection.ExecuteScalarAsync<int>(
                """
                SELECT COUNT(*) FROM relay.outbox_messages
                WHERE processed_on_utc IS NULL AND attempt_count = 0 AND next_attempt_on_utc > now() + interval '2 seconds'
                """));
            Assert.True(host.Services.GetRequiredService<OutboxActivityTracker>().IsBusy);

            release.SetResult();
            await WaitForEmptyOutboxAsync(host);
            Assert.All(probe.Dispatched, message => Assert.Equal(message.Key == failing ? 2 : 1, message.Value));
            Assert.Equal(Enumerable.Range(0, messages), probe.Consumed.Order());
            Assert.Equal(1, await connection.ExecuteScalarAsync<int>("SELECT COUNT(*) FROM relay.outbox_messages WHERE attempt_count = 1"));
        }
        finally
        {
            release.TrySetResult();
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task OnlyAStoppedProcess_GivesUpASlowMessage()
    {
        TaskCompletionSource release = new(TaskCreationOptions.RunContinuationsAsynchronously);
        Probe firstProbe = new(1, requireOverlap: false) { BeforeRelay = (_, _) => release.Task };
        Probe secondProbe = new(1, requireOverlap: false);
        using IHost first = await StartHostAsync(firstProbe, outboxWorkers: 1, consumerConcurrency: 2);
        IHost? second = null;

        try
        {
            await EmitAsync(first, 1);
            await using NpgsqlConnection connection = await first.Services.GetRequiredService<NpgsqlDataSource>().OpenConnectionAsync();
            using CancellationTokenSource timeout = new(TestTimeout);
            while (await connection.ExecuteScalarAsync<int>(
                "SELECT COUNT(*) FROM relay.outbox_messages WHERE next_attempt_on_utc > now() + interval '2 seconds'") == 0)
            {
                await Task.Delay(20, timeout.Token);
            }

            // The poll finds the message due before the lease is renewed, but the process still handles it.
            await connection.ExecuteAsync("UPDATE relay.outbox_messages SET next_attempt_on_utc = now()");
            first.Services.GetRequiredService<OutboxWakeupSignal<RelayDbContext>>().Pulse();
            await Task.Delay(200, timeout.Token);
            second = await StartHostAsync(secondProbe, outboxWorkers: 1, consumerConcurrency: 2);

            // Longer than the first lease, so it must have been renewed.
            await Task.Delay(TimeSpan.FromSeconds(6), CancellationToken.None);
            Assert.Equal(1, Assert.Single(firstProbe.Dispatched).Value);
            Assert.Empty(secondProbe.Dispatched);

            await first.StopAsync();
            await WaitForEmptyOutboxAsync(second);
            Assert.Equal(1, Assert.Single(firstProbe.Dispatched).Value);
            Assert.Equal(1, Assert.Single(secondProbe.Dispatched).Value);
        }
        finally
        {
            release.TrySetResult();
            await first.StopAsync();
            if (second is not null)
            {
                await second.StopAsync();
                second.Dispose();
            }
        }
    }

    [Fact]
    public async Task OneWorkerAndOneConsumer_HandleMessagesInOutboxOrder()
    {
        // More than two batches of 25, so the order also holds from one batch to the next.
        const int messages = 60;
        // The first takes longer than a worker's patience: the others still wait.
        Probe probe = new(messages, requireOverlap: false) { BeforeRelay = (sequence, _) => Task.Delay(sequence == 0 ? 1200 : 0) };
        using IHost host = await StartHostAsync(probe, outboxWorkers: 1, consumerConcurrency: 1);

        try
        {
            await EmitAsync(host, messages);
            await probe.AllConsumed;
            await WaitForEmptyOutboxAsync(host);

            Assert.Equal(1, probe.MaxDispatching);
            Assert.Equal(Enumerable.Range(0, messages), probe.Consumed);
            Assert.All(probe.Dispatched.Values, count => Assert.Equal(1, count));
        }
        finally
        {
            await host.StopAsync();
        }
    }

    private sealed class BatchClock(DateTimeOffset now) : TimeProvider
    {
        public override DateTimeOffset GetUtcNow() => now;

        public void Advance(TimeSpan elapsed) => now += elapsed;
    }

    private static MeterListener ListenForParked(Action<long> record)
    {
        MeterListener listener = new();
        listener.InstrumentPublished = (instrument, meterListener) =>
        {
            if (instrument is { Name: "outbox.parked", Unit: "{message}", Meter.Name: OutboxTelemetry.MeterName })
            {
                meterListener.EnableMeasurementEvents(instrument);
            }
        };
        listener.SetMeasurementEventCallback<long>((_, value, tags, _) =>
        {
            if (tags.ToArray().Contains(new KeyValuePair<string, object?>("context", nameof(RelayDbContext))))
            {
                record(value);
            }
        });
        listener.Start();
        return listener;
    }

    [Fact]
    public async Task ParkedMetric_UsesTheAttemptPersistedAfterTheBatchFinishes()
    {
        long parkedCount = 0;
        using MeterListener listener = ListenForParked(value => Interlocked.Add(ref parkedCount, value));
        BatchClock clock = new(DateTimeOffset.UtcNow);
        Probe probe = new(1, requireOverlap: false)
        {
            BeforeRelay = (_, _) =>
            {
                // The first message failed at age 29s. Its peer completes after the 30s retry boundary.
                clock.Advance(TimeSpan.FromSeconds(2));
                return Task.CompletedTask;
            }
        };
        using IHost host = await StartHostAsync(
            probe, outboxWorkers: 1, consumerConcurrency: 1, maxAttempts: 2, retryDelaySeconds: 30, clock: clock);
        try
        {
            Guid id = Guid.CreateVersion7();
            await EmitAsync(host, relay => relay.EmitPoisonBeforePeer(id, clock.GetUtcNow().UtcDateTime));
            FailedOutboxMessage parked = await WaitForParkedAsync(host);
            Assert.Equal(id, parked.Id);
            Assert.Equal(2, parked.Attempts);
            Assert.Equal(1, host.Services.GetRequiredService<PoisonState>().BrokenCalls);
            Assert.Equal(1, Interlocked.Read(ref parkedCount));
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task ParkedMessage_IsListedAndCounted_AndRetriedWithoutRepeatingTheHandlersThatRan()
    {
        long parkedCount = 0;
        using MeterListener listener = ListenForParked(value => Interlocked.Add(ref parkedCount, value));

        using IHost host = await StartHostAsync(new Probe(0, requireOverlap: false), outboxWorkers: 1, consumerConcurrency: 1, maxAttempts: 2);
        try
        {
            OutboxRecovery recovery = host.Services.GetRequiredService<OutboxRecovery>();
            PoisonState state = host.Services.GetRequiredService<PoisonState>();
            Guid id = Guid.CreateVersion7();
            await EmitAsync(host, relay => relay.EmitPoison(id));

            FailedOutboxMessage parked = await WaitForParkedAsync(host);
            Assert.Equal(id, parked.Id);
            Assert.Equal("Relay", parked.Module);
            Assert.Equal("PoisonDomainEvent.v1", parked.Type);
            Assert.Equal(DateTimeKind.Utc, parked.OccurredOnUtc.Kind);
            Assert.Equal(2, parked.Attempts);
            Assert.Null(parked.NextAttemptOnUtc);
            Assert.Equal("Still broken.", parked.Error);
            Assert.Equal((1, 2), (state.HealthyCalls, state.BrokenCalls));
            Assert.Equal(1, Interlocked.Read(ref parkedCount));

            // The retry starts at attempt 1, so with 2 attempts one more failure parks the message again.
            Assert.True((await recovery.RetryAsync("rELAY", id)).IsSuccess);
            Assert.Equal(id, (await WaitForParkedAsync(host)).Id);
            Assert.Equal((1, 3), (state.HealthyCalls, state.BrokenCalls));
            Assert.Equal(2, Interlocked.Read(ref parkedCount));

            state.Repair();
            Assert.True((await recovery.RetryAsync("Relay", id)).IsSuccess);
            await WaitForEmptyOutboxAsync(host);
            Assert.Equal((1, 4), (state.HealthyCalls, state.BrokenCalls));
            Assert.Empty(await recovery.ListFailedAsync());

            // A processed message, an unknown id and an unknown module cannot be retried.
            Assert.Equal(ErrorType.NotFound, (await recovery.RetryAsync("Relay", id)).Error.Type);
            Assert.Equal(ErrorType.NotFound, (await recovery.RetryAsync("Relay", Guid.NewGuid())).Error.Type);
            Assert.Equal(ErrorType.NotFound, (await recovery.RetryAsync("Unknown", id)).Error.Type);
        }
        finally
        {
            await host.StopAsync();
        }
    }

    private static async Task<FailedOutboxMessage> WaitForParkedAsync(IHost host)
    {
        OutboxRecovery recovery = host.Services.GetRequiredService<OutboxRecovery>();
        OutboxActivityTracker tracker = host.Services.GetRequiredService<OutboxActivityTracker>();
        using CancellationTokenSource timeout = new(TestTimeout);
        while (true)
        {
            FailedOutboxMessage? message = (await recovery.ListFailedAsync(timeout.Token)).SingleOrDefault();
            if (message is { IsParked: true } && !tracker.IsBusy)
            {
                return message;
            }

            await Task.Delay(20, timeout.Token);
        }
    }

    /// <summary>All messages are written in one transaction, so the workers see them at once, after one pulse.</summary>
    private static Task EmitAsync(IHost host, int messages) => EmitAsync(host, relay => relay.Emit(messages));

    private static async Task EmitAsync(IHost host, Action<Relay> emit)
    {
        await using AsyncServiceScope scope = host.Services.CreateAsyncScope();
        DbSession session = scope.ServiceProvider.GetRequiredService<DbSession>();
        ModuleOutbox<RelayDbContext> outbox = scope.ServiceProvider.GetRequiredService<ModuleOutbox<RelayDbContext>>();

        Relay relay = new();
        emit(relay);
        await session.InTransactionAsync(() => outbox.AddAsync(session, CancellationToken.None, relay), CancellationToken.None);
    }

    private static async Task WaitForEmptyOutboxAsync(IHost host)
    {
        NpgsqlDataSource dataSource = host.Services.GetRequiredService<NpgsqlDataSource>();
        OutboxActivityTracker tracker = host.Services.GetRequiredService<OutboxActivityTracker>();
        await using NpgsqlConnection connection = await dataSource.OpenConnectionAsync();

        using CancellationTokenSource timeout = new(TestTimeout);
        while (tracker.IsBusy ||
               await connection.ExecuteScalarAsync<int>("SELECT COUNT(*) FROM relay.outbox_messages WHERE processed_on_utc IS NULL") > 0)
        {
            await Task.Delay(20, timeout.Token);
        }
    }

    private async Task<IHost> StartHostAsync(
        Probe probe, int outboxWorkers, int consumerConcurrency, int maxAttempts = 10, int retryDelaySeconds = 0, TimeProvider? clock = null)
    {
        DefaultTypeMap.MatchNamesWithUnderscores = true;

        HostApplicationBuilder builder = Host.CreateEmptyApplicationBuilder(new HostApplicationBuilderSettings());
        builder.Logging.ClearProviders();
        builder.Configuration.AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["Outbox:Workers"] = outboxWorkers.ToString(System.Globalization.CultureInfo.InvariantCulture),
            ["Outbox:MaxAttempts"] = maxAttempts.ToString(System.Globalization.CultureInfo.InvariantCulture),
            ["Outbox:RetryDelaySeconds"] = retryDelaySeconds.ToString(System.Globalization.CultureInfo.InvariantCulture),
            ["EventBus:ConsumerConcurrency"] = consumerConcurrency.ToString(System.Globalization.CultureInfo.InvariantCulture)
        });

        builder.Services.AddSingleton(NpgsqlDataSource.Create(_postgres.GetConnectionString()));
        builder.Services.AddSingleton<OutboxSerializerRegistry>();
        builder.Services.AddSingleton<OutboxActivityTracker>();
        builder.Services.AddSingleton<OutboxWorkerCount>();
        builder.Services.AddSingleton<OutboxRecovery>();
        builder.Services.Configure<OutboxOptions>(builder.Configuration.GetSection(OutboxOptions.SectionName));
        builder.Services.AddEventBus(builder.Configuration);
        builder.Services.AddModuleDatabase<RelayDbContext>("Relay", "relay");

        builder.Services.AddSingleton(clock ?? TimeProvider.System);
        builder.Services.AddSingleton(probe);
        builder.Services.AddScoped<IDomainEventHandler<RelayedDomainEvent>, RelayedDomainEventHandler>();
        builder.Services.AddSingleton<PoisonState>();
        builder.Services.AddScoped<IDomainEventHandler<PoisonDomainEvent>, HealthyPoisonHandler>();
        builder.Services.AddScoped<IDomainEventHandler<PoisonDomainEvent>, BrokenPoisonHandler>();
        builder.Services.AddIdempotentIntegrationEventHandler<RelayedIntegrationEvent, RelayedIntegrationEventHandler, RelayDbContext>(
            "relay.relayed");

        IHost host = builder.Build();
        await using (AsyncServiceScope scope = host.Services.CreateAsyncScope())
        {
            await scope.ServiceProvider.GetRequiredService<RelayDbContext>().Database.EnsureCreatedAsync();
        }

        Assert.Equal(outboxWorkers, host.Services.GetRequiredService<OutboxWorkerCount>().Value);
        await host.StartAsync();
        return host;
    }
}
