using System.Diagnostics;
using System.Text.Json;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using Microsoft.EntityFrameworkCore.Storage;
using Orbit.Common.Application.EventBus;
using Orbit.Common.Infrastructure.Outbox;

namespace Orbit.Common.Infrastructure.Inbox;

public static class InboxTelemetry
{
    public const string ActivitySourceName = "Orbit.Common.Inbox";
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
        string legacyName = typeof(TInnerHandler).Name;
        using Activity? activity = InboxTelemetry.ActivitySource.StartActivity($"inbox.consume {typeof(TInnerHandler).Name}");
        activity?.SetTag("messaging.inbox.consumer", subscriptionName);
        activity?.SetTag("messaging.message.id", integrationEvent.Id.ToString());

        bool ownsTransaction = dbContext.Database.CurrentTransaction is null;
        IDbContextTransaction? transaction = ownsTransaction
            ? await dbContext.Database.BeginTransactionAsync(cancellationToken)
            : null;

        try
        {
            await dbContext.Database.ExecuteSqlAsync(
                $"SELECT pg_advisory_xact_lock(hashtextextended({integrationEvent.Id}::text || ':' || {subscriptionName}, 1))",
                cancellationToken);
            bool alreadyConsumed = await dbContext
                .Set<InboxMessageConsumer>()
                .AnyAsync(
                    c => c.InboxMessageId == integrationEvent.Id && (c.Name == subscriptionName || c.Name == legacyName || c.Name.EndsWith("." + legacyName)),
                    cancellationToken);

            if (alreadyConsumed)
            {
                activity?.SetTag("messaging.inbox.duplicate_skipped", true);
                return;
            }

            bool messageRecorded = await dbContext
                .Set<InboxMessage>()
                .AnyAsync(m => m.Id == integrationEvent.Id, cancellationToken);

            if (!messageRecorded)
            {
                dbContext.Set<InboxMessage>().Add(new InboxMessage
                {
                    Id = integrationEvent.Id,
                    Type = integrationEvent.GetType().FullName ?? integrationEvent.GetType().Name,
                    Content = JsonSerializer.Serialize(
                        integrationEvent,
                        integrationEvent.GetType(),
                        OutboxSerializerRegistry.JsonOptions),
                    OccurredOnUtc = integrationEvent.OccurredOnUtc,
                    ProcessedOnUtc = DateTime.UtcNow
                });
            }

            dbContext.Set<InboxMessageConsumer>().Add(new InboxMessageConsumer(integrationEvent.Id, subscriptionName));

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
