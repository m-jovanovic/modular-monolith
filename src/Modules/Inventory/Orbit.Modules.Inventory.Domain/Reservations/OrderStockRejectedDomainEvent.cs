using Orbit.Common.Domain;

namespace Orbit.Modules.Inventory.Domain.Reservations;

public sealed record OrderStockRejectedDomainEvent(
    Guid OrderId,
    string OrderNumber,
    string Reason) : DomainEvent;
