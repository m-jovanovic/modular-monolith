using System.Collections.Concurrent;
using System.Diagnostics;
using System.Diagnostics.Metrics;
using System.Reflection;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Threading.Channels;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Infrastructure.Data;

namespace Orbit.Common.Infrastructure.Outbox;

public static class OutboxTelemetry
{
    public const string ActivitySourceName = "Orbit.Common.Outbox";
    public const string MeterName = "Orbit.Common.Outbox";

    public static readonly ActivitySource ActivitySource = new(ActivitySourceName);
    public static readonly Meter Meter = new(MeterName);

    public static readonly Counter<long> DispatchedCounter =
        Meter.CreateCounter<long>("orbit.outbox.dispatched", description: "Domain events dispatched from PostgreSQL outbox.");

    public static readonly Counter<long> FailedCounter =
        Meter.CreateCounter<long>("orbit.outbox.failed", description: "Domain events that failed outbox processing.");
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

        builder.HasIndex(o => new { o.ProcessedOnUtc, o.OccurredOnUtc });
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

public sealed class OutboxWakeupSignal<TDbContext>
    where TDbContext : DbContext
{
    private readonly Channel<bool> _channel = Channel.CreateBounded<bool>(
        new BoundedChannelOptions(1)
        {
            FullMode = BoundedChannelFullMode.DropWrite,
            SingleReader = true,
            SingleWriter = false
        });

    public void Pulse() => _channel.Writer.TryWrite(true);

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
        if (descriptors is null)
        {
            return;
        }

        foreach (RegisteredModuleSchema descriptor in descriptors)
        {
            RegisterDomainEventsFrom(descriptor.DomainAssembly);
        }
    }

    public void RegisterDomainEventsFrom(Assembly domainAssembly)
    {
        IEnumerable<Type> eventTypes = domainAssembly
            .GetTypes()
            .Where(t => t is { IsAbstract: false, IsInterface: false } && typeof(IDomainEvent).IsAssignableFrom(t));

        foreach (Type type in eventTypes)
        {
            _domainEventTypes[type.Name] = type;
            _domainEventTypes[WireName(type)] = type;
            _domainEventTypes[type.FullName ?? type.Name] = type;
            if (type.Namespace?.Split('.') is [ "Orbit", "Modules", var module, .. ])
            {
                _domainEventTypes[$"{module}.{type.Name}"] = type;
                _domainEventTypes[$"io.{type.Namespace.ToLowerInvariant()}.{type.Name}"] = type;
                if (type.Namespace == "Orbit.Modules.Inventory.Domain.Reservations")
                {
                    _domainEventTypes[$"Orbit.Modules.Inventory.Domain.Stock.{type.Name}"] = type;
                }
            }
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
            payload["id"] ??= JsonValue.Create(rowId.Value);
            payload["occurredOnUtc"] ??= JsonValue.Create(rowTime.Value);
        }

        return (IDomainEvent)(payload.Deserialize(eventType, JsonOptions)
            ?? throw new InvalidOperationException($"Failed to deserialize domain event '{typeName}'."));
    }
}

public sealed class InsertOutboxMessagesInterceptor<TDbContext>(OutboxWakeupSignal<TDbContext> signal)
    : SaveChangesInterceptor
    where TDbContext : DbContext
{
    private bool _wroteOutboxMessages;

    public override ValueTask<InterceptionResult<int>> SavingChangesAsync(
        DbContextEventData eventData,
        InterceptionResult<int> result,
        CancellationToken cancellationToken = default)
    {
        if (eventData.Context is TDbContext context)
        {
            _wroteOutboxMessages = InsertOutboxMessages(context);
        }

        return base.SavingChangesAsync(eventData, result, cancellationToken);
    }

    public override ValueTask<int> SavedChangesAsync(
        SaveChangesCompletedEventData eventData,
        int result,
        CancellationToken cancellationToken = default)
    {
        if (_wroteOutboxMessages && eventData.Context is TDbContext)
        {
            _wroteOutboxMessages = false;
            signal.Pulse();
        }

        return base.SavedChangesAsync(eventData, result, cancellationToken);
    }

    private static bool InsertOutboxMessages(DbContext context)
    {
        string? traceParent = Activity.Current?.Id;

        OutboxMessage[] outboxMessages = context
            .ChangeTracker
            .Entries<Entity>()
            .Select(entry => entry.Entity)
            .SelectMany(entity =>
            {
                IReadOnlyCollection<IDomainEvent> domainEvents = entity.DomainEvents.ToArray();
                entity.ClearDomainEvents();
                return domainEvents;
            })
            .Select(domainEvent => new OutboxMessage
            {
                Id = domainEvent.Id,
                Type = OutboxSerializerRegistry.WireName(domainEvent.GetType()),
                Content = JsonSerializer.Serialize(
                    domainEvent,
                    domainEvent.GetType(),
                    OutboxSerializerRegistry.JsonOptions),
                TraceParent = traceParent,
                OccurredOnUtc = domainEvent.OccurredOnUtc
            })
            .ToArray();

        if (outboxMessages.Length == 0)
        {
            return false;
        }

        context.Set<OutboxMessage>().AddRange(outboxMessages);
        return true;
    }
}

public sealed class OutboxActivityTracker
{
    private int _inFlightBatches;

    public bool IsBusy => Volatile.Read(ref _inFlightBatches) > 0;

    internal void EnterBatch() => Interlocked.Increment(ref _inFlightBatches);

    internal void ExitBatch() => Interlocked.Decrement(ref _inFlightBatches);
}

internal sealed class ModuleOutboxProcessor<TDbContext>(
    IServiceScopeFactory scopeFactory,
    OutboxWakeupSignal<TDbContext> signal,
    OutboxSerializerRegistry serializerRegistry,
    OutboxActivityTracker activityTracker,
    ILogger<ModuleOutboxProcessor<TDbContext>> logger) : BackgroundService
    where TDbContext : DbContext
{
    private const int BatchSize = 25;
    private const int FallbackPollSeconds = 2;
    private readonly Dictionary<Guid, DateTime> _retryAfter = [];

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        await Task.Delay(TimeSpan.FromMilliseconds(250), stoppingToken);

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

            await signal.WaitForSignalOrTimeoutAsync(TimeSpan.FromSeconds(FallbackPollSeconds), stoppingToken);
        }
    }

    private async Task<int> ProcessBatchAsync(CancellationToken cancellationToken)
    {
        activityTracker.EnterBatch();
        try
        {
            await using AsyncServiceScope scope = scopeFactory.CreateAsyncScope();
            TDbContext dbContext = scope.ServiceProvider.GetRequiredService<TDbContext>();

            DateTime now = DateTime.UtcNow;
            foreach (Guid expired in _retryAfter.Where(entry => entry.Value <= now).Select(entry => entry.Key).ToArray())
            {
                _retryAfter.Remove(expired);
            }

            Guid[] deferred = _retryAfter.Keys.ToArray();
            List<OutboxMessage> messages = await dbContext
                .Set<OutboxMessage>()
                .Where(m => (m.ProcessedOnUtc == null || m.Error != null) && !deferred.Contains(m.Id))
                .OrderBy(m => m.OccurredOnUtc)
                .Take(BatchSize)
                .ToListAsync(cancellationToken);

            if (messages.Count == 0)
            {
                return 0;
            }

            string contextName = typeof(TDbContext).Name;

            foreach (OutboxMessage message in messages)
            {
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

                Exception? failure = null;
                try
                {
                    IDomainEvent domainEvent = serializerRegistry.Deserialize(message.Type, message.Content, message.Id, message.OccurredOnUtc);
                    Type handlerServiceType = typeof(IDomainEventHandler<>).MakeGenericType(domainEvent.GetType());
                    IDomainEventHandler[] handlers = scope.ServiceProvider.GetServices(handlerServiceType).OfType<IDomainEventHandler>().ToArray();
                    if (handlers.Length == 0)
                    {
                        throw new InvalidOperationException($"No handler registered for outbox event '{message.Type}'.");
                    }

                    foreach (IDomainEventHandler handler in handlers)
                    {
                        string handlerName = handler.GetType().Name;
                        bool alreadyHandled = await dbContext
                            .Set<OutboxMessageConsumer>()
                            .AnyAsync(
                                c => c.OutboxMessageId == message.Id && (c.Name == handlerName || c.Name.EndsWith("." + handlerName)),
                                cancellationToken);

                        if (alreadyHandled)
                        {
                            continue;
                        }

                        await handler.Handle(domainEvent, cancellationToken);
                        dbContext.Set<OutboxMessageConsumer>().Add(new OutboxMessageConsumer(message.Id, handlerName));
                    }

                    OutboxTelemetry.DispatchedCounter.Add(
                        1,
                        new KeyValuePair<string, object?>("context", contextName));
                }
                catch (Exception ex)
                {
                    failure = ex;
                    _retryAfter[message.Id] = DateTime.UtcNow.AddSeconds(30);
                    activity?.SetStatus(ActivityStatusCode.Error, ex.Message);
                    OutboxTelemetry.FailedCounter.Add(
                        1,
                        new KeyValuePair<string, object?>("context", contextName));

                    logger.LogError(
                        ex,
                        "Failed processing outbox message {MessageId} ({MessageType}) in {DbContextName}.",
                        message.Id,
                        message.Type,
                        contextName);
                }

                message.ProcessedOnUtc = failure is null ? DateTime.UtcNow : null;
                message.Error = failure?.Message is { Length: > 2000 } error ? error[..2000] : failure?.Message;
            }

            await dbContext.SaveChangesAsync(cancellationToken);
            return messages.Count;
        }
        finally
        {
            activityTracker.ExitBatch();
        }
    }
}
