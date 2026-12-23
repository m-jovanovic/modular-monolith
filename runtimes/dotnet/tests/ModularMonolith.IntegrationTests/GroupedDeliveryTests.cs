using Dapper;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using ModularMonolith.Common;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Common.Inbox;
using ModularMonolith.Common.Outbox;
using Npgsql;
using Testcontainers.PostgreSql;
using Xunit;

namespace ModularMonolith.IntegrationTests;

/// <summary>
/// Events that wait for a busy consumer are handled in one transaction, and that changes nothing else: each is
/// still handled exactly once, in order, and one that fails takes no other event with it.
/// </summary>
public sealed class GroupedDeliveryTests : IAsyncLifetime
{
    private static readonly TimeSpan TestTimeout = TimeSpan.FromSeconds(60);

    private readonly PostgreSqlContainer _postgres = new PostgreSqlBuilder("postgres:18-alpine")
        .WithCommand("-c", "fsync=off", "-c", "synchronous_commit=off", "-c", "full_page_writes=off")
        .Build();

    public sealed class LedgerDbContext(DbContextOptions<LedgerDbContext> options) : DbContext(options)
    {
        protected override void OnModelCreating(ModelBuilder modelBuilder)
        {
            modelBuilder.HasDefaultSchema("ledger");
            modelBuilder.ApplyConfiguration(new OutboxMessageConfiguration());
            modelBuilder.ApplyConfiguration(new OutboxMessageConsumerConfiguration());
            modelBuilder.ApplyConfiguration(new InboxMessageConfiguration());
            modelBuilder.ApplyConfiguration(new InboxMessageConsumerConfiguration());
        }
    }

    public sealed record EntryIntegrationEvent(Guid Id, DateTime OccurredOnUtc, int Number) : IntegrationEvent(Id, OccurredOnUtc);

    /// <summary>Holds the first event until the test has queued the others behind it.</summary>
    public sealed class Gate
    {
        public TaskCompletionSource Entered { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);

        public TaskCompletionSource Open { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
    }

    public sealed class EntryHandler(Gate gate, DbSession session)
        : IntegrationEventHandler<EntryIntegrationEvent>, IGroupedIntegrationEventHandler<EntryIntegrationEvent>
    {
        public Task LockAsync(IReadOnlyCollection<EntryIntegrationEvent> integrationEvents, CancellationToken cancellationToken) =>
            session.ExecuteAsync("SELECT pg_advisory_xact_lock(1)", null, cancellationToken);

        public override async Task Handle(EntryIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
        {
            if (integrationEvent.Number == 0)
            {
                gate.Entered.TrySetResult();
                await gate.Open.Task.WaitAsync(TestTimeout, cancellationToken);
            }

            await session.WriteAsync(
                "INSERT INTO ledger.entries (number) VALUES (@Number)", new { integrationEvent.Number }, cancellationToken);
            if (integrationEvent.Number < 0)
            {
                throw new InvalidOperationException("Refused entry.");
            }
        }
    }

    public Task InitializeAsync() => _postgres.StartAsync();

    public Task DisposeAsync() => _postgres.DisposeAsync().AsTask();

    [Fact]
    public async Task WaitingEvents_ShareOneTransaction_InOrder_AndDuplicatesAreSkipped()
    {
        using IHost host = await StartHostAsync();
        try
        {
            EntryIntegrationEvent[] waiting = [.. Enumerable.Range(1, 10).Select(Entry)];
            // The same event twice in one group, and once more after the group committed.
            Task[] published = await PublishBehindAHeldEventAsync(host, [.. waiting, waiting[3]]);
            await Task.WhenAll(published);
            await host.Services.GetRequiredService<IEventBus>().PublishAsync(waiting[5]);

            await using NpgsqlConnection connection = await OpenAsync(host);
            Assert.Equal(Enumerable.Range(0, 11), await connection.QueryAsync<int>("SELECT number FROM ledger.entries ORDER BY position"));
            Assert.Equal(11, await connection.ExecuteScalarAsync<int>("SELECT COUNT(*) FROM ledger.inbox_message_consumers"));
            Assert.Equal(11, await connection.ExecuteScalarAsync<int>("SELECT COUNT(*) FROM ledger.inbox_messages"));
            Assert.Equal(2, await connection.ExecuteScalarAsync<int>("SELECT COUNT(DISTINCT xmin::text) FROM ledger.entries"));
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task AFailingEvent_IsDeadLetteredAlone_AndTheRestOfItsGroupIsHandledOnce()
    {
        using IHost host = await StartHostAsync();
        try
        {
            EntryIntegrationEvent poison = Entry(-1);
            Task[] published = await PublishBehindAHeldEventAsync(host, [Entry(1), Entry(2), poison, Entry(3)]);

            await Task.WhenAll(published[0], published[1], published[2], published[4]);
            await Assert.ThrowsAsync<InvalidOperationException>(() => published[3]);

            await using NpgsqlConnection connection = await OpenAsync(host);
            Assert.Equal([0, 1, 2, 3], await connection.QueryAsync<int>("SELECT number FROM ledger.entries ORDER BY position"));
            Assert.Equal(4, await connection.ExecuteScalarAsync<int>("SELECT COUNT(*) FROM ledger.inbox_message_consumers"));

            DeadLetterItem deadLetter = Assert.Single(host.Services.GetRequiredService<EventBusDiagnostics>().GetDeadLetters());
            Assert.Equal(poison.Id, deadLetter.EventId);
            Assert.Equal(2, deadLetter.Attempts);
        }
        finally
        {
            await host.StopAsync();
        }
    }

    private static EntryIntegrationEvent Entry(int number) => new(Guid.CreateVersion7(), DateTime.UtcNow, number);

    /// <summary>The first returned task is the held event, the others follow <paramref name="waiting"/>.</summary>
    private static async Task<Task[]> PublishBehindAHeldEventAsync(IHost host, EntryIntegrationEvent[] waiting)
    {
        IEventBus eventBus = host.Services.GetRequiredService<IEventBus>();
        Gate gate = host.Services.GetRequiredService<Gate>();

        Task held = eventBus.PublishAsync(Entry(0));
        await gate.Entered.Task.WaitAsync(TestTimeout);
        Task[] published = [held, .. waiting.Select(e => eventBus.PublishAsync(e))];
        Assert.Equal(waiting.Length, await eventBus.GetPendingCountAsync("ledger.entry"));
        gate.Open.SetResult();
        return published;
    }

    private static async Task<NpgsqlConnection> OpenAsync(IHost host) =>
        await host.Services.GetRequiredService<NpgsqlDataSource>().OpenConnectionAsync();

    private async Task<IHost> StartHostAsync()
    {
        HostApplicationBuilder builder = Host.CreateEmptyApplicationBuilder(new HostApplicationBuilderSettings());
        builder.Logging.ClearProviders();
        builder.Configuration.AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["EventBus:ConsumerConcurrency"] = "1",
            ["EventBus:MaxDeliveryAttempts"] = "2",
            ["EventBus:InitialRetryDelayMs"] = "1"
        });

        builder.Services.AddSingleton(NpgsqlDataSource.Create(_postgres.GetConnectionString()));
        builder.Services.AddSingleton<OutboxSerializerRegistry>();
        builder.Services.AddSingleton<OutboxActivityTracker>();
        builder.Services.AddSingleton<OutboxWorkerCount>();
        builder.Services.AddSingleton<OutboxRecovery>();
        builder.Services.Configure<OutboxOptions>(builder.Configuration.GetSection(OutboxOptions.SectionName));
        builder.Services.AddEventBus(builder.Configuration);
        builder.Services.AddModuleDatabase<LedgerDbContext>("Ledger", "ledger");
        builder.Services.AddSingleton<Gate>();
        builder.Services.AddIdempotentIntegrationEventHandler<EntryIntegrationEvent, EntryHandler, LedgerDbContext>("ledger.entry");

        IHost host = builder.Build();
        await using (AsyncServiceScope scope = host.Services.CreateAsyncScope())
        {
            await scope.ServiceProvider.GetRequiredService<LedgerDbContext>().Database.EnsureCreatedAsync();
        }

        await using (NpgsqlConnection connection = await OpenAsync(host))
        {
            await connection.ExecuteAsync(
                "CREATE TABLE ledger.entries (position int GENERATED ALWAYS AS IDENTITY, number int NOT NULL)");
        }

        await host.StartAsync();
        return host;
    }
}
