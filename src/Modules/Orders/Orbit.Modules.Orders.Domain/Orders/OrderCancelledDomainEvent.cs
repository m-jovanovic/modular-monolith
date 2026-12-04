using Orbit.Common.Domain;

namespace Orbit.Modules.Orders.Domain.Orders;

public sealed record OrderCancelledDomainEvent(
    Guid OrderId,
    string OrderNumber,
    string Reason) : DomainEvent;
