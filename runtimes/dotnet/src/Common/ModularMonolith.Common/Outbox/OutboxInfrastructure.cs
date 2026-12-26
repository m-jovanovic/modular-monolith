using System.Collections.Concurrent;
using System.Diagnostics;
using System.Diagnostics.Metrics;
using System.Reflection;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Threading.Channels;
using Dapper;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using Npgsql;

namespace ModularMonolith.Common.Outbox;

public static class OutboxTelemetry
{
    public const string ActivitySourceName = "ModularMonolith.Common.Outbox";
    public const string MeterName = "ModularMonolith.Common.Outbox";

    public static readonly ActivitySource ActivitySource = new(ActivitySourceName);
    public static readonly Meter Meter = new(MeterName);

    public static readonly Counter<long> DispatchedCounter =
        Meter.CreateCounter<long>("outbox.dispatched", description: "Domain events dispatched from PostgreSQL outbox.");

    public static readonly Counter<long> FailedCounter =
        Meter.CreateCounter<long>("outbox.failed", description: "Domain events that failed outbox processing.");

    public static readonly Counter<long> ParkedCounter =
        Meter.CreateCounter<long>("outbox.parked", unit: "{message}", description: "Domain events that used up their outbox attempts.");
}

public sealed class OutboxMessage
{
    public Guid Id { get; init; }

    public string Type { get; init; } = string.Empty;

    public string Content { get; init; } = string.Empty;

    public string? TraceParent { get; init; }

    public DateTime OccurredOnUtc { get; init; }

    public DateTime? ProcessedOnUtc { get; set; }

    public string? Error { get; set; }

    public int AttemptCount { get; set; }

    public DateTime? NextAttemptOnUtc { get; set; }
}

public sealed class OutboxOptions
{
    public const string SectionName = "Outbox";

    /// <summary>After this many failed attempts a message stays unprocessed ("parked") until <see cref="OutboxRecovery"/> retries it.</summary>
    public int MaxAttempts { get; set; } = 10;

    /// <summary>The longest wait between two attempts, see <see cref="NextAttempt"/>.</summary>
    public int RetryDelaySeconds { get; set; } = 30;

    /// <summary>
    /// The attempt count of a message that failed again, and how long it waits for the next attempt. A young message
    /// waits a quarter of its age, so it is handled soon after a short outage. The quick retries count only once per
    /// <see cref="RetryDelaySeconds"/> of its age, so it is parked as late as if every wait were a full one.
    /// </summary>
    public (int Attempts, TimeSpan Delay) NextAttempt(int attempts, TimeSpan age)
    {
        TimeSpan delay = TimeSpan.FromSeconds(Math.Max(1, age.TotalSeconds / 4));
        TimeSpan longest = TimeSpan.FromSeconds(RetryDelaySeconds);
        return delay < longest
            ? (Math.Max(Math.Max(1, attempts), 1 + (int)(age / longest)), delay)
            : (attempts + 1, longest);
    }

    /// <summary>
    /// Processed outbox rows and inbox records older than this are deleted (with their consumer rows), so the
    /// tables and the event payloads they hold do not grow forever. Zero or less keeps them indefinitely.
    /// </summary>
    public int RetentionDays { get; set; } = 7;

    /// <summary>
    /// Outbox workers per module in this process, competing through <c>FOR UPDATE SKIP LOCKED</c>. Capped by
    /// <see cref="OutboxWorkerCount"/> so claimed batches cannot take the whole connection pool.
    /// </summary>
    public int Workers { get; set; } = 4;
}

/// <summary>
/// The outbox workers each module runs in this process. A worker holds its connection for the whole batch while
/// the handlers it waits for need connections of their own, so the configured number is capped at half the pool
/// divided by the number of modules.
/// </summary>
public sealed class OutboxWorkerCount
{
    public OutboxWorkerCount(
        NpgsqlDataSource dataSource,
        IEnumerable<RegisteredModuleSchema> modules,
        IOptions<OutboxOptions> options,
        ILogger<OutboxWorkerCount> logger)
    {
        int configured = options.Value.Workers;
        int poolMax = new NpgsqlConnectionStringBuilder(dataSource.ConnectionString).MaxPoolSize;
        int moduleCount = modules.Count();
        Value = Effective(configured, poolMax, moduleCount);

        if (Value != configured)
        {
            logger.LogInformation(
                "Outbox runs {Workers} worker(s) per module instead of the configured {Configured}: the pool allows {PoolMax} connections for {ModuleCount} modules.",
                Value,
                configured,
                poolMax,
                moduleCount);
        }
    }

    public int Value { get; }

    /// <summary><c>min(configured, max(1, floor(poolMax / (2 * moduleCount))))</c>, never below 1.</summary>
    public static int Effective(int configured, int poolMax, int moduleCount) =>
        Math.Min(Math.Max(1, configured), Math.Max(1, poolMax / (2 * Math.Max(1, moduleCount))));
}

/// <summary>Deletes processed outbox messages and inbox records past the retention window, in small batches.</summary>
public static class MessageRetention
{
    public static readonly TimeSpan Interval = TimeSpan.FromHours(1);

    private const int BatchSize = 1000;

    public static async Task<int> PurgeAsync(NpgsqlDataSource dataSource, string schema, int retentionDays, CancellationToken cancellationToken)
    {
        if (retentionDays <= 0)
        {
            return 0;
        }

        await using NpgsqlConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);
        int purged = 0;
        foreach (string sql in new[] { ModuleSql.PurgeOutbox(schema, BatchSize), ModuleSql.PurgeInbox(schema, BatchSize) })
        {
            int deleted;
            do
            {
                deleted = await connection.ExecuteScalarAsync<int>(
                    new CommandDefinition(sql, new { retention_days = retentionDays }, cancellationToken: cancellationToken));
                purged += deleted;
            }
            while (deleted == BatchSize);
        }

        return purged;
    }
}

public sealed class OutboxMessageConsumer(Guid outboxMessageId, string name)
{
    public Guid OutboxMessageId { get; init; } = outboxMessageId;

    public string Name { get; init; } = name;
}

public sealed class OutboxMessageConfiguration : IEntityTypeConfiguration<OutboxMessage>
{
    public void Configure(EntityTypeBuilder<OutboxMessage> builder)
    {
        builder.ToTable("outbox_messages");

        builder.HasKey(o => o.Id);

        builder.Property(o => o.Type).HasMaxLength(300).IsRequired();
        builder.Property(o => o.Content).HasColumnType("jsonb").IsRequired();
        builder.Property(o => o.TraceParent).HasMaxLength(128);
        builder.Property(o => o.Error).HasMaxLength(2000);

        builder.Property(o => o.AttemptCount).HasDefaultValue(0);

        // Pending rows are claimed oldest first; processed rows are found by age for retention.
        builder.HasIndex(o => o.OccurredOnUtc)
            .HasDatabaseName("ix_outbox_messages_pending")
            .HasFilter("processed_on_utc IS NULL");
        builder.HasIndex(o => o.ProcessedOnUtc)
            .HasDatabaseName("ix_outbox_messages_processed_on_utc")
            .HasFilter("processed_on_utc IS NOT NULL");
    }
}

public sealed class OutboxMessageConsumerConfiguration : IEntityTypeConfiguration<OutboxMessageConsumer>
{
    public void Configure(EntityTypeBuilder<OutboxMessageConsumer> builder)
    {
        builder.ToTable("outbox_message_consumers");

        builder.HasKey(c => new { c.OutboxMessageId, c.Name });

        builder.Property(c => c.Name).HasMaxLength(500).IsRequired();
    }
}

/// <summary>
/// Wakes a module's outbox workers. The channel holds at most one pulse and each pulse is read by one worker, so
/// a pulse wakes one idle worker (or the next one to become idle), never all of them.
/// </summary>
public abstract class OutboxWakeupSignal
{
    private readonly Channel<bool> _channel = Channel.CreateBounded<bool>(
        new BoundedChannelOptions(1)
        {
            FullMode = BoundedChannelFullMode.DropWrite,
            SingleReader = false,
            SingleWriter = false
        });

    public void Pulse() => _channel.Writer.TryWrite(true);

    public async ValueTask WaitForSignalAsync(CancellationToken cancellationToken) =>
        await _channel.Reader.ReadAsync(cancellationToken);

    public async ValueTask WaitForSignalOrTimeoutAsync(TimeSpan fallbackInterval, CancellationToken cancellationToken)
    {
        using CancellationTokenSource timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeoutCts.CancelAfter(fallbackInterval);

        try
        {
            await _channel.Reader.ReadAsync(timeoutCts.Token);
        }
        catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
        {
            // Fallback polling interval elapsed; check outbox for pending messages.
        }
    }
}

/// <summary>The wakeup signal of the module that owns <typeparamref name="TDbContext"/>.</summary>
public sealed class OutboxWakeupSignal<TDbContext> : OutboxWakeupSignal
    where TDbContext : DbContext;

public sealed class OutboxSerializerRegistry
{
    private readonly ConcurrentDictionary<string, Type> _domainEventTypes = new(StringComparer.Ordinal);

    public static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        NumberHandling = System.Text.Json.Serialization.JsonNumberHandling.AllowReadingFromString
    };

    public OutboxSerializerRegistry(IEnumerable<RegisteredModuleSchema>? descriptors = null)
    {
        foreach (Assembly assembly in (descriptors ?? []).Select(d => d.DbContextType.Assembly).Distinct())
        {
            RegisterDomainEventsFrom(assembly);
        }
    }

    public void RegisterDomainEventsFrom(Assembly assembly)
    {
        IEnumerable<Type> eventTypes = assembly
            .GetTypes()
            .Where(t => t is { IsAbstract: false, IsInterface: false } && typeof(IDomainEvent).IsAssignableFrom(t));

        foreach (Type type in eventTypes)
        {
            _domainEventTypes[WireName(type)] = type;
        }
    }

    public static string WireName(Type eventType) => $"{eventType.Name}.v1";

    public IDomainEvent Deserialize(string typeName, string json, Guid? rowId = null, DateTime? rowTime = null)
    {
        if (!_domainEventTypes.TryGetValue(typeName, out Type? eventType))
        {
            throw new InvalidOperationException($"Unregistered domain event type '{typeName}'.");
        }

        JsonObject payload = JsonNode.Parse(json)?.AsObject() ?? throw new JsonException("Missing outbox payload.");
        if (rowId.HasValue && rowTime.HasValue)
        {
            // The receipt key and event time must stay stable even when a replay carries stale metadata.
            payload["id"] = rowId.Value;
            payload["occurredOnUtc"] = rowTime.Value;
        }

        return (IDomainEvent)(payload.Deserialize(eventType, JsonOptions)
            ?? throw new InvalidOperationException($"Failed to deserialize domain event '{typeName}'."));
    }
}

/// <summary>
/// Writes a module's domain events to its <c>outbox_messages</c> table inside the use case's transaction, and wakes
/// the module's outbox processor once that transaction commits.
/// </summary>
public sealed class ModuleOutbox<TDbContext>(
    IEnumerable<RegisteredModuleSchema> modules,
    OutboxWakeupSignal<TDbContext> signal)
    where TDbContext : DbContext
{
    private readonly string _insertSql = ModuleSql.InsertOutboxMessage(
        modules.FirstOrDefault(m => m.DbContextType == typeof(TDbContext))?.SchemaName
        ?? throw new InvalidOperationException($"{typeof(TDbContext).Name} is not a registered module."));

    /// <summary>Moves the domain events raised on <paramref name="entities"/> into the outbox.</summary>
    public async Task AddAsync(DbSession session, CancellationToken cancellationToken, params IEnumerable<Entity> entities)
    {
        string? traceParent = EventBusTelemetry.ToTraceParent(Activity.Current?.Context);
        bool wrote = false;

        foreach (Entity entity in entities)
        {
            IDomainEvent[] domainEvents = [.. entity.DomainEvents];
            entity.ClearDomainEvents();

            foreach (IDomainEvent domainEvent in domainEvents)
            {
                await session.WriteAsync(
                    _insertSql,
                    new
                    {
                        domainEvent.Id,
                        Type = OutboxSerializerRegistry.WireName(domainEvent.GetType()),
                        Content = JsonSerializer.Serialize(domainEvent, domainEvent.GetType(), OutboxSerializerRegistry.JsonOptions),
                        TraceParent = traceParent,
                        domainEvent.OccurredOnUtc
                    },
                    cancellationToken);
                wrote = true;
            }
        }

        if (wrote)
        {
            session.AfterCommit(signal.Pulse);
        }
    }
}

public sealed class OutboxActivityTracker
{
    private int _inFlightBatches;

    public bool IsBusy => Volatile.Read(ref _inFlightBatches) > 0;

    internal void EnterBatch() => Interlocked.Increment(ref _inFlightBatches);

    internal void ExitBatch() => Interlocked.Decrement(ref _inFlightBatches);
}

/// <summary>
/// Polls one module's outbox with <see cref="OutboxWorkerCount"/> workers. Rows are claimed with
/// <c>FOR UPDATE SKIP LOCKED</c> inside a transaction, so any number of workers and instances can run side by side
/// without dispatching the same message twice. A worker starts the messages of its batch in claim order and has at
/// most <see cref="EventBusOptions.ConsumerConcurrency"/> of them in flight, as many as one subscription handles at
/// the same time. A failed message is retried until <see cref="OutboxOptions.MaxAttempts"/>, see
/// <see cref="OutboxOptions.NextAttempt"/>.
/// </summary>
internal sealed class ModuleOutboxProcessor<TDbContext>(
    IServiceScopeFactory scopeFactory,
    NpgsqlDataSource dataSource,
    IEnumerable<RegisteredModuleSchema> modules,
    OutboxWakeupSignal<TDbContext> signal,
    OutboxSerializerRegistry serializerRegistry,
    OutboxActivityTracker activityTracker,
    OutboxWorkerCount workerCount,
    IOptions<OutboxOptions> options,
    IOptions<EventBusOptions> eventBusOptions,
    ILogger<ModuleOutboxProcessor<TDbContext>> logger,
    TimeProvider? timeProvider = null) : BackgroundService
    where TDbContext : DbContext
{
    private const int BatchSize = 25;
    private const int FallbackPollSeconds = 2;

    /// <summary>
    /// A worker waits this long for a message, and then leaves it to finish on its own, so one slow subscriber does
    /// not hold up the module's other events. While any message is left, something is slow and the wait is short.
    /// </summary>
    private const int PatienceMs = 1000;
    private const int ShortPatienceMs = 25;

    /// <summary>Bounds the messages that finish on their own, per module. At the limit the workers wait again.</summary>
    private const int MaxLeft = 1000;

    /// <summary>
    /// No other process claims a left message during its lease, which is renewed until the message is finished. If
    /// the process dies, the message is dispatched again when the lease ends. A normal stop gives the leases back.
    /// </summary>
    private const int LeaseSeconds = 5;
    private const int LeaseIntervalMs = 1000;
    private const int ReleaseTimeoutMs = 2000;

    private readonly OutboxOptions _options = options.Value;
    private readonly int _dispatchConcurrency = eventBusOptions.Value.EffectiveConsumerConcurrency;
    private readonly string _schema = modules.FirstOrDefault(m => m.DbContextType == typeof(TDbContext))?.SchemaName
        ?? throw new InvalidOperationException($"{typeof(TDbContext).Name} is not a registered module.");
    private DateTime _nextPurgeUtc = DateTime.MinValue;

    /// <summary>The messages that finish on their own.</summary>
    private readonly ConcurrentDictionary<Guid, byte> _left = new();

    private string ClaimSql => field ??= ModuleSql.ClaimOutboxBatch(_schema, BatchSize);

    private string ConsumersSql => field ??= ModuleSql.OutboxConsumersOf(_schema);

    private string CompleteBatchSql => field ??= ModuleSql.CompleteOutboxBatch(_schema);

    private string LeaseSql => field ??= ModuleSql.LeaseOutbox(_schema);

    private string FailedSql => field ??= ModuleSql.MarkOutboxFailed(_schema);

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        await Task.Delay(TimeSpan.FromMilliseconds(250), stoppingToken);

        try
        {
            await Task.WhenAll(
                Enumerable.Range(0, workerCount.Value).Select(worker => RunWorkerAsync(worker, stoppingToken))
                    .Append(RenewLeasesAsync(stoppingToken)));
        }
        finally
        {
            // Another process can now dispatch the messages that were still being handled at once.
            using CancellationTokenSource timeout = new(ReleaseTimeoutMs);
            await LeaseLeftAsync(0, timeout.Token);
        }
    }

    /// <summary>
    /// Keeps other processes from claiming the messages that finish on their own, with one statement for all of them.
    /// </summary>
    private async Task RenewLeasesAsync(CancellationToken stoppingToken)
    {
        while (!stoppingToken.IsCancellationRequested)
        {
            await Task.Delay(LeaseIntervalMs, stoppingToken);
            await LeaseLeftAsync(LeaseSeconds, stoppingToken);
        }
    }

    private async Task LeaseLeftAsync(int seconds, CancellationToken cancellationToken)
    {
        if (_left.IsEmpty)
        {
            return;
        }

        try
        {
            await using AsyncServiceScope scope = scopeFactory.CreateAsyncScope();
            await LeaseAsync(scope.ServiceProvider.GetRequiredService<DbSession>(), [.. _left.Keys], seconds, cancellationToken);
        }
        catch (Exception ex) when (seconds == 0 || !cancellationToken.IsCancellationRequested)
        {
            logger.LogWarning(ex, "Writing the leases of slow outbox messages in {DbContextName} failed.", typeof(TDbContext).Name);
        }
    }

    /// <summary>
    /// A commit pulses the signal and wakes one idle worker. A worker that claims a full batch wakes one more
    /// before it dispatches, so the number of busy workers follows the backlog. Only the first worker also polls
    /// on a timer (and purges), so idle workers add no database load.
    /// </summary>
    private async Task RunWorkerAsync(int worker, CancellationToken stoppingToken)
    {
        while (!stoppingToken.IsCancellationRequested)
        {
            try
            {
                int processed;
                do
                {
                    processed = await ProcessBatchAsync(stoppingToken);
                }
                while (processed == BatchSize && !stoppingToken.IsCancellationRequested);
            }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
            {
                break;
            }
            catch (Exception ex)
            {
                logger.LogWarning(
                    ex,
                    "Outbox poll cycle for {DbContextName} encountered an error; will retry.",
                    typeof(TDbContext).Name);
            }

            if (worker == 0)
            {
                await PurgeExpiredMessagesAsync(stoppingToken);
                await signal.WaitForSignalOrTimeoutAsync(TimeSpan.FromSeconds(FallbackPollSeconds), stoppingToken);
            }
            else
            {
                await signal.WaitForSignalAsync(stoppingToken);
            }
        }
    }

    private async Task PurgeExpiredMessagesAsync(CancellationToken cancellationToken)
    {
        if (DateTime.UtcNow < _nextPurgeUtc)
        {
            return;
        }

        _nextPurgeUtc = DateTime.UtcNow.Add(MessageRetention.Interval);
        try
        {
            int purged = await MessageRetention.PurgeAsync(dataSource, _schema, _options.RetentionDays, cancellationToken);
            if (purged > 0)
            {
                logger.LogInformation("Purged {Count} expired outbox and inbox messages from {Schema}.", purged, _schema);
            }
        }
        catch (Exception ex) when (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested)
        {
            logger.LogWarning(ex, "Purging expired messages for {DbContextName} failed; will retry.", typeof(TDbContext).Name);
        }
    }

    private async Task<int> ProcessBatchAsync(CancellationToken cancellationToken)
    {
        activityTracker.EnterBatch();
        try
        {
            await using AsyncServiceScope scope = scopeFactory.CreateAsyncScope();
            DbSession session = scope.ServiceProvider.GetRequiredService<DbSession>();
            int count = 0;

            // This transaction only holds the claim and writes back the outcome. Every message is dispatched in a
            // scope of its own, so a domain event handler that writes commits by itself and must be idempotent.
            await session.InTransactionAsync(
                async () =>
                {
                    List<OutboxMessage> messages = await session.QueryAsync<OutboxMessage>(
                        ClaimSql,
                        new { _options.MaxAttempts },
                        cancellationToken);
                    count = messages.Count;
                    if (count == 0)
                    {
                        return;
                    }

                    if (count == BatchSize && workerCount.Value > 1)
                    {
                        // More may be waiting behind a full batch: let one more worker claim while this one dispatches.
                        signal.Pulse();
                    }

                    ILookup<Guid, string> alreadyHandled = await GetAlreadyHandledAsync(session, messages, cancellationToken);
                    DispatchOutcome?[] outcomes = new DispatchOutcome?[count];
                    await Parallel.ForEachAsync(
                        Enumerable.Range(0, count),
                        new ParallelOptions { MaxDegreeOfParallelism = _dispatchConcurrency, CancellationToken = cancellationToken },
                        async (index, _) => outcomes[index] = await DispatchOrLeaveAsync(messages[index], alreadyHandled, cancellationToken));

                    await CompleteBatchAsync(session, [.. outcomes.OfType<DispatchOutcome>()], cancellationToken);
                    Guid[] left = [.. messages.Where((_, index) => outcomes[index] is null).Select(m => m.Id)];
                    if (left.Length > 0)
                    {
                        await LeaseAsync(session, left, LeaseSeconds, cancellationToken);
                    }
                },
                cancellationToken);

            return count;
        }
        finally
        {
            activityTracker.ExitBatch();
        }
    }

    /// <summary>
    /// Dispatches one message and waits for it, but not longer than its patience. A message that takes longer keeps
    /// running and writes its own outcome; this returns null. With one consumer per subscription the messages are
    /// handled in order, so the next one always waits.
    /// </summary>
    private async Task<DispatchOutcome?> DispatchOrLeaveAsync(
        OutboxMessage message,
        ILookup<Guid, string> alreadyHandled,
        CancellationToken cancellationToken)
    {
        if (_left.ContainsKey(message.Id))
        {
            // Its lease ended because it could not be renewed, but this process still handles it.
            return null;
        }

        Task<DispatchOutcome> dispatch = DispatchAsync(message, alreadyHandled, cancellationToken);
        if (_dispatchConcurrency == 1)
        {
            return await dispatch;
        }

        try
        {
            int patienceMs = _left.IsEmpty ? PatienceMs : ShortPatienceMs;
            return await dispatch.WaitAsync(TimeSpan.FromMilliseconds(patienceMs), cancellationToken);
        }
        catch (TimeoutException)
        {
            // Still being handled.
        }

        if (_left.Count >= MaxLeft)
        {
            return await dispatch;
        }

        if (_left.IsEmpty)
        {
            logger.LogWarning(
                "Outbox message {MessageId} ({MessageType}) in {DbContextName} is slow; the outbox continues without waiting for it.",
                message.Id,
                message.Type,
                typeof(TDbContext).Name);
        }

        _left.TryAdd(message.Id, 0);
        activityTracker.EnterBatch();
        _ = FinishLeftAsync(message.Id, dispatch, cancellationToken);
        return null;
    }

    /// <summary>
    /// Waits for a message that no batch waits for and writes its outcome. If the write fails, the message is
    /// dispatched again when its lease ends. When the process stops first, the message stays in <see cref="_left"/>
    /// and <see cref="ExecuteAsync"/> gives its lease back.
    /// </summary>
    private async Task FinishLeftAsync(Guid messageId, Task<DispatchOutcome> dispatch, CancellationToken cancellationToken)
    {
        try
        {
            DispatchOutcome outcome = await dispatch.WaitAsync(cancellationToken);
            await using AsyncServiceScope scope = scopeFactory.CreateAsyncScope();
            DbSession session = scope.ServiceProvider.GetRequiredService<DbSession>();
            // The batch that claimed the message may still hold its row. The update waits for that commit.
            await session.InTransactionAsync(() => CompleteBatchAsync(session, [outcome], cancellationToken), cancellationToken);
        }
        catch (Exception) when (cancellationToken.IsCancellationRequested)
        {
            return;
        }
        catch (Exception ex)
        {
            logger.LogError(ex, "Writing the outcome of slow outbox message {MessageId} in {DbContextName} failed.", messageId, typeof(TDbContext).Name);
        }
        finally
        {
            activityTracker.ExitBatch();
        }

        _left.TryRemove(messageId, out _);
    }

    private Task<int> LeaseAsync(DbSession session, Guid[] ids, int seconds, CancellationToken cancellationToken) =>
        session.ExecuteAsync(LeaseSql, new { LeaseSeconds = seconds, Ids = ids }, cancellationToken);

    /// <summary>
    /// The handlers an earlier attempt already ran (each is recorded once it succeeds), so a retry skips them. Only
    /// a retried message can have any.
    /// </summary>
    private async Task<ILookup<Guid, string>> GetAlreadyHandledAsync(
        DbSession session,
        List<OutboxMessage> messages,
        CancellationToken cancellationToken)
    {
        Guid[] retried = [.. messages.Where(m => m.AttemptCount > 0).Select(m => m.Id)];
        List<OutboxMessageConsumer> consumers = retried.Length == 0
            ? []
            : await session.QueryAsync<OutboxMessageConsumer>(ConsumersSql, new { MessageIds = retried }, cancellationToken);

        return consumers.ToLookup(c => c.OutboxMessageId, c => c.Name);
    }

    /// <summary>
    /// The batch commits or rolls back as one transaction, so what its messages have to write back (the handlers
    /// that ran, the messages that are done) is written once at the end instead of after every message.
    /// </summary>
    private async Task CompleteBatchAsync(DbSession session, DispatchOutcome[] outcomes, CancellationToken cancellationToken)
    {
        Guid[] processedIds = [.. outcomes.Where(o => o.Failure is null).Select(o => o.Message.Id)];
        (Guid MessageId, string Handler)[] handled =
            [.. outcomes.SelectMany(o => o.HandlersThatRan.Select(handler => (o.Message.Id, handler)))];

        if (handled.Length > 0 || processedIds.Length > 0)
        {
            await session.ExecuteAsync(
                CompleteBatchSql,
                new
                {
                    HandledMessageIds = handled.Select(h => h.MessageId).ToArray(),
                    HandlerNames = handled.Select(h => h.Handler).ToArray(),
                    ProcessedOnUtc = DateTime.UtcNow,
                    ProcessedIds = processedIds
                },
                cancellationToken);
        }

        foreach (DispatchOutcome outcome in outcomes)
        {
            if (outcome.Failure is Exception failure)
            {
                DateTime now = (timeProvider ?? TimeProvider.System).GetUtcNow().UtcDateTime;
                (int attempts, TimeSpan delay) = _options.NextAttempt(outcome.Message.AttemptCount, now - outcome.Message.OccurredOnUtc);
                // PostgreSQL counts Unicode characters and rejects NUL, even in a stored exception message.
                string error = string.Concat(failure.Message.EnumerateRunes().Take(2000)
                    .Select(rune => rune.Value == 0 ? "�" : rune.ToString()));
                await session.ExecuteAsync(
                    FailedSql,
                    new
                    {
                        outcome.Message.Id,
                        AttemptCount = attempts,
                        Error = error,
                        NextAttemptOnUtc = now + delay
                    },
                    cancellationToken);
                session.AfterCommit(() => RecordFailure(outcome.Message, failure, attempts));
            }
        }

        if (processedIds.Length > 0)
        {
            session.AfterCommit(() => OutboxTelemetry.DispatchedCounter.Add(
                processedIds.Length,
                new KeyValuePair<string, object?>("context", typeof(TDbContext).Name)));
        }
    }

    private async Task<DispatchOutcome> DispatchAsync(
        OutboxMessage message,
        ILookup<Guid, string> alreadyHandled,
        CancellationToken cancellationToken)
    {
        string contextName = typeof(TDbContext).Name;
        ActivityContext parentContext = default;
        if (!string.IsNullOrWhiteSpace(message.TraceParent))
        {
            ActivityContext.TryParse(message.TraceParent, null, out parentContext);
        }

        using Activity? activity = OutboxTelemetry.ActivitySource.StartActivity(
            $"outbox.dispatch {contextName}",
            ActivityKind.Producer,
            parentContext);
        activity?.SetTag("messaging.outbox.context", contextName);
        activity?.SetTag("messaging.message.id", message.Id.ToString());
        activity?.SetTag("messaging.domain_event.type", message.Type);

        List<string> handlersThatRan = [];
        try
        {
            IDomainEvent domainEvent = serializerRegistry.Deserialize(message.Type, message.Content, message.Id, message.OccurredOnUtc);
            await using AsyncServiceScope scope = scopeFactory.CreateAsyncScope();
            Type handlerServiceType = typeof(IDomainEventHandler<>).MakeGenericType(domainEvent.GetType());
            IDomainEventHandler[] handlers = scope.ServiceProvider.GetServices(handlerServiceType).OfType<IDomainEventHandler>().ToArray();
            if (handlers.Length == 0)
            {
                throw new InvalidOperationException($"No handler registered for outbox event '{message.Type}'.");
            }

            foreach (IDomainEventHandler handler in handlers)
            {
                string handlerName = handler.GetType().Name;
                if (alreadyHandled[message.Id].Contains(handlerName))
                {
                    continue;
                }

                await handler.Handle(domainEvent, cancellationToken);
                handlersThatRan.Add(handlerName);
            }

            return new DispatchOutcome(message, handlersThatRan, null);
        }
        catch (Exception ex) when (ex is not OperationCanceledException || !cancellationToken.IsCancellationRequested)
        {
            activity?.SetStatus(ActivityStatusCode.Error, ex.Message);
            return new DispatchOutcome(message, handlersThatRan, ex);
        }
    }

    private void RecordFailure(OutboxMessage message, Exception failure, int attempt)
    {
        string contextName = typeof(TDbContext).Name;
        OutboxTelemetry.FailedCounter.Add(1, new KeyValuePair<string, object?>("context", contextName));
        if (attempt >= _options.MaxAttempts)
        {
            OutboxTelemetry.ParkedCounter.Add(1, new KeyValuePair<string, object?>("context", contextName));
        }

        logger.LogError(
            failure,
            "Failed outbox message {MessageId} ({MessageType}) in {DbContextName}, attempt {Attempt}/{MaxAttempts}.",
            message.Id,
            message.Type,
            contextName,
            attempt,
            _options.MaxAttempts);
    }

    /// <summary>What one dispatched message writes back: the handlers that ran, and the error when one failed.</summary>
    private sealed record DispatchOutcome(OutboxMessage Message, IReadOnlyList<string> HandlersThatRan, Exception? Failure);
}
