namespace ModularMonolith.Common.Domain;

public abstract record DomainEvent(Guid Id, DateTime OccurredOnUtc) : IDomainEvent
{
    protected DomainEvent()
        : this(Guid.CreateVersion7(), DateTime.UtcNow)
    {
    }
}
