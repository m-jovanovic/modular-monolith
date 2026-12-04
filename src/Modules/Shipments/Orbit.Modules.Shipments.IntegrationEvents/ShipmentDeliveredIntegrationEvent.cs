using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Shipments.IntegrationEvents;

public sealed record ShipmentDeliveredIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid ShipmentId,
    string ShipmentNumber,
    Guid OrderId,
    DateTime DeliveredAtUtc) : IntegrationEvent(Id, OccurredOnUtc);
