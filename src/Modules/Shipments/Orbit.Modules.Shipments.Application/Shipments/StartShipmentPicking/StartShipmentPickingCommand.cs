using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Shipments.Application.Shipments.StartShipmentPicking;

public sealed record StartShipmentPickingCommand(Guid ShipmentId) : ICommand;
