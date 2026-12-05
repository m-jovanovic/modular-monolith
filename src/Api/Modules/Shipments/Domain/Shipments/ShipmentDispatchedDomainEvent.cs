using Orbit.Common.Domain;

namespace Orbit.Modules.Shipments.Domain.Shipments;

public sealed record ShipmentDispatchedDomainEvent(
    Guid ShipmentId,
    string ShipmentNumber,
    Guid OrderId,
    string Carrier,
    string TrackingCode) : DomainEvent;
