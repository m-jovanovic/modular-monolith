using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Shipments.Application.Shipments.DispatchShipment;

public sealed record DispatchShipmentCommand(
    Guid ShipmentId,
    string Carrier,
    string? TrackingCode) : ICommand;
