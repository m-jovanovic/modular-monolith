using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Shipments.Application.Shipments.MarkShipmentPacked;

public sealed record MarkShipmentPackedCommand(Guid ShipmentId) : ICommand;
