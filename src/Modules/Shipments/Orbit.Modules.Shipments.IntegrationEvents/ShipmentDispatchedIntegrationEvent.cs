using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Shipments.IntegrationEvents;

public sealed record ShipmentDispatchedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid ShipmentId,
    string ShipmentNumber,
    Guid OrderId,
    string Carrier,
    string TrackingCode) : IntegrationEvent(Id, OccurredOnUtc);
