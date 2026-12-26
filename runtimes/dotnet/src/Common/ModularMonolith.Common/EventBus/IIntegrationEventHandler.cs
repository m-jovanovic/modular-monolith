using System.Diagnostics;

namespace ModularMonolith.Common.EventBus;

public interface IIntegrationEventHandler
{
    Task Handle(IIntegrationEvent integrationEvent, CancellationToken cancellationToken = default);
}

public interface IIntegrationEventHandler<in TIntegrationEvent> : IIntegrationEventHandler
    where TIntegrationEvent : IIntegrationEvent
{
    Task Handle(TIntegrationEvent integrationEvent, CancellationToken cancellationToken = default);
}

/// <summary>The inbox side of <see cref="GroupedIntegrationEventHandler{TIntegrationEvent}"/>, without its type.</summary>
internal interface IIntegrationEventGroupHandler
{
    /// <summary>
    /// Handles the events in one transaction. <paramref name="startActivity"/> starts the consumer span of the event
    /// at that index, which stays current while the event is handled.
    /// </summary>
    Task HandleGroupAsync(
        IReadOnlyList<IIntegrationEvent> integrationEvents,
        Func<int, Activity?> startActivity,
        CancellationToken cancellationToken);
}

public abstract class IntegrationEventHandler<TIntegrationEvent> : IIntegrationEventHandler<TIntegrationEvent>
    where TIntegrationEvent : IIntegrationEvent
{
    public abstract Task Handle(TIntegrationEvent integrationEvent, CancellationToken cancellationToken = default);

    public Task Handle(IIntegrationEvent integrationEvent, CancellationToken cancellationToken = default) =>
        Handle((TIntegrationEvent)integrationEvent, cancellationToken);
}

/// <summary>
/// A handler whose events may share a transaction when several of them are waiting, so they cost one commit
/// together. Each event is still claimed and handled on its own, in the order it was published. When one of them
/// fails, nothing of the group is kept and every event is delivered again by itself, with its own retries.
/// </summary>
public abstract class GroupedIntegrationEventHandler<TIntegrationEvent> : IntegrationEventHandler<TIntegrationEvent>
    where TIntegrationEvent : IIntegrationEvent
{
    /// <summary>
    /// Takes every lock that handling <paramref name="integrationEvents"/> will take, in one sorted statement per
    /// kind of lock. Two groups that locked event by event would deadlock.
    /// </summary>
    public abstract Task LockAsync(IReadOnlyCollection<TIntegrationEvent> integrationEvents, CancellationToken cancellationToken);
}
