using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Shipments.Application.Shipments.ConfirmShipmentDelivery;

public sealed record ConfirmShipmentDeliveryCommand(Guid ShipmentId) : ICommand;
