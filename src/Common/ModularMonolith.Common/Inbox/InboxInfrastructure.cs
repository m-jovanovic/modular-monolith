using System.Diagnostics;
using System.Text.Json;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Microsoft.EntityFrameworkCore.Storage;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Common.Outbox;

namespace ModularMonolith.Common.Inbox;

public static class InboxTelemetry
{
    public const string ActivitySourceName = "ModularMonolith.Common.Inbox";
    public static readonly ActivitySource ActivitySource = new(ActivitySourceName);
}

public sealed class InboxMessage
{
    public Guid Id { get; init; }

    public string Type { get; init; } = string.Empty;

    public string Content { get; init; } = string.Empty;

    public DateTime OccurredOnUtc { get; init; }

    public DateTime ProcessedOnUtc { get; init; }
}

public sealed class InboxMessageConsumer(Guid inboxMessageId, string name)
{
    public Guid InboxMessageId { get; init; } = inboxMessageId;

    public string Name { get; init; } = name;
}

public sealed class InboxMessageConfiguration : IEntityTypeConfiguration<InboxMessage>
{
    public void Configure(EntityTypeBuilder<InboxMessage> builder)
    {
        builder.ToTable("inbox_messages");

        builder.HasKey(i => i.Id);

        builder.Property(i => i.Type).HasMaxLength(300).IsRequired();
        builder.Property(i => i.Content).HasColumnType("jsonb").IsRequired();

        builder.HasIndex(i => i.ProcessedOnUtc);
    }
}

public sealed class InboxMessageConsumerConfiguration : IEntityTypeConfiguration<InboxMessageConsumer>
{
    public void Configure(EntityTypeBuilder<InboxMessageConsumer> builder)
    {
        builder.ToTable("inbox_message_consumers");

        builder.HasKey(c => new { c.InboxMessageId, c.Name });

        builder.Property(c => c.Name).HasMaxLength(500).IsRequired();
    }
}

/// <summary>
/// Exactly-once consumption per (message id, subscription). The handler's transaction first inserts the
/// <c>inbox_message_consumers</c> row with <c>ON CONFLICT DO NOTHING</c>: the primary key is the lock. A concurrent
/// duplicate blocks on that key until the first transaction commits (then it inserts nothing and skips) or rolls
/// back (then it claims the message and runs). No advisory locks and no read-then-write race.
/// </summary>
internal sealed class IdempotentIntegrationEventHandler<TIntegrationEvent, TInnerHandler, TDbContext>(
    TInnerHandler innerHandler,
    TDbContext dbContext,
    string subscriptionName) : IntegrationEventHandler<TIntegrationEvent>
    where TIntegrationEvent : class, IIntegrationEvent
    where TInnerHandler : class, IIntegrationEventHandler<TIntegrationEvent>
    where TDbContext : DbContext
{
    public override async Task Handle(TIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
    {
        using Activity? activity = InboxTelemetry.ActivitySource.StartActivity($"inbox.consume {subscriptionName}");
        activity?.SetTag("messaging.inbox.consumer", subscriptionName);
        activity?.SetTag("messaging.message.id", integrationEvent.Id.ToString());

        string schema = dbContext.Model.FindEntityType(typeof(InboxMessageConsumer))?.GetSchema()
            ?? throw new InvalidOperationException($"{typeof(TDbContext).Name} does not map inbox_message_consumers to a schema.");

        // The handler's whole transaction rolls back on failure, so EF's per-SaveChanges savepoints only add two
        // round trips each.
        dbContext.Database.AutoSavepointsEnabled = false;
        bool ownsTransaction = dbContext.Database.CurrentTransaction is null;
        IDbContextTransaction? transaction = ownsTransaction
            ? await dbContext.Database.BeginTransactionAsync(cancellationToken)
            : null;

        try
        {
            int claimed = await dbContext.Database.ExecuteSqlRawAsync(
                ModuleSql.ClaimInboxConsumer(schema),
                [integrationEvent.Id, subscriptionName],
                cancellationToken);

            if (claimed == 0)
            {
                activity?.SetTag("messaging.inbox.duplicate_skipped", true);
                return;
            }

            await dbContext.Database.ExecuteSqlRawAsync(
                ModuleSql.RecordInboxMessage(schema),
                [
                    integrationEvent.Id,
                    EventBusSubscriptions.TopicName(integrationEvent.GetType()),
                    JsonSerializer.Serialize(integrationEvent, integrationEvent.GetType(), OutboxSerializerRegistry.JsonOptions),
                    integrationEvent.OccurredOnUtc
                ],
                cancellationToken);

            await innerHandler.Handle(integrationEvent, cancellationToken);
            await dbContext.SaveChangesAsync(cancellationToken);

            if (transaction is not null)
            {
                await transaction.CommitAsync(cancellationToken);
            }
        }
        finally
        {
            if (transaction is not null)
            {
                await transaction.DisposeAsync();
            }
        }
    }
}
