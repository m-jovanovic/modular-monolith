using Orbit.Common.Domain;

namespace Orbit.Modules.Shipments.Domain.Shipments;

public sealed record ShipmentDeliveredDomainEvent(
    Guid ShipmentId,
    string ShipmentNumber,
    Guid OrderId,
    DateTime DeliveredAtUtc) : DomainEvent;
