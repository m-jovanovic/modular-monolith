using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Shipments.Application.Shipments.CancelShipmentByOrder;

public sealed record CancelShipmentByOrderCommand(Guid OrderId) : ICommand;
