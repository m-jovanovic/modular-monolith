using System.Diagnostics;
using System.Text.Json;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;
using ModularMonolith.Common.Database;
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
    DbSession session,
    string schema,
    string subscriptionName) : IntegrationEventHandler<TIntegrationEvent>, IIntegrationEventGroupHandler
    where TIntegrationEvent : class, IIntegrationEvent
    where TInnerHandler : class, IIntegrationEventHandler<TIntegrationEvent>
    where TDbContext : DbContext
{
    private readonly string _claimSql = ModuleSql.ClaimInboxMessage(schema);
    private readonly string _claimGroupSql = ModuleSql.ClaimInboxMessages(schema);

    public override async Task Handle(TIntegrationEvent integrationEvent, CancellationToken cancellationToken = default)
    {
        using Activity? activity = InboxTelemetry.ActivitySource.StartActivity($"inbox.consume {subscriptionName}");
        activity?.SetTag("messaging.inbox.consumer", subscriptionName);
        activity?.SetTag("messaging.message.id", integrationEvent.Id.ToString());

        // The claim, the inbox record and everything the inner handler writes share one transaction: the inner
        // handler's own InTransactionAsync joins it.
        await session.InTransactionAsync(
            async () =>
            {
                int claimed = await session.ExecuteScalarAsync<int>(
                    _claimSql,
                    new
                    {
                        integrationEvent.Id,
                        Name = subscriptionName,
                        Type = EventBusSubscriptions.TopicName(integrationEvent.GetType()),
                        Content = JsonSerializer.Serialize(integrationEvent, integrationEvent.GetType(), OutboxSerializerRegistry.JsonOptions),
                        integrationEvent.OccurredOnUtc
                    },
                    cancellationToken);

                if (claimed == 0)
                {
                    activity?.SetTag("messaging.inbox.duplicate_skipped", true);
                    return;
                }

                await innerHandler.Handle(integrationEvent, cancellationToken);
            },
            cancellationToken);
    }

    public async Task HandleGroupAsync(
        IReadOnlyList<IIntegrationEvent> integrationEvents,
        Func<int, Activity?> startActivity,
        CancellationToken cancellationToken)
    {
        IGroupedIntegrationEventHandler<TIntegrationEvent> groupedHandler =
            (IGroupedIntegrationEventHandler<TIntegrationEvent>)(object)innerHandler;

        // All or nothing: one transaction holds every claim and everything the inner handler writes for them.
        await session.InTransactionAsync(
            async () =>
            {
                HashSet<Guid> claimed = [.. await session.QueryAsync<Guid>(
                    _claimGroupSql,
                    new
                    {
                        Ids = integrationEvents.Select(e => e.Id).ToArray(),
                        Contents = integrationEvents
                            .Select(e => JsonSerializer.Serialize(e, e.GetType(), OutboxSerializerRegistry.JsonOptions))
                            .ToArray(),
                        OccurredOnUtc = integrationEvents.Select(e => e.OccurredOnUtc).ToArray(),
                        Name = subscriptionName,
                        Type = EventBusSubscriptions.TopicName(typeof(TIntegrationEvent))
                    },
                    cancellationToken)];

                TIntegrationEvent[] owned = [.. integrationEvents.Where(e => claimed.Contains(e.Id)).Cast<TIntegrationEvent>()];
                if (owned.Length > 0)
                {
                    await groupedHandler.LockAsync(owned, cancellationToken);
                }

                for (int index = 0; index < integrationEvents.Count; index++)
                {
                    using Activity? delivery = startActivity(index);
                    using Activity? activity = InboxTelemetry.ActivitySource.StartActivity($"inbox.consume {subscriptionName}");
                    activity?.SetTag("messaging.inbox.consumer", subscriptionName);
                    activity?.SetTag("messaging.message.id", integrationEvents[index].Id.ToString());

                    // Removing the claim also skips an event that is in the group twice.
                    if (claimed.Remove(integrationEvents[index].Id))
                    {
                        await innerHandler.Handle((TIntegrationEvent)integrationEvents[index], cancellationToken);
                    }
                    else
                    {
                        activity?.SetTag("messaging.inbox.duplicate_skipped", true);
                    }
                }
            },
            cancellationToken);
    }
}
