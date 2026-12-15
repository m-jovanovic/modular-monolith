using ModularMonolith.Common.Domain;

namespace ModularMonolith.Modules.Shipments.Domain.Shipments;

public sealed record OrderCancellationAcceptedDomainEvent(Guid OrderId, string OrderNumber) : DomainEvent;
