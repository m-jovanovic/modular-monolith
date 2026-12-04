using Orbit.Common.Application.Messaging;
using Orbit.Modules.Shipments.Application.Shipments.GetShipments;

namespace Orbit.Modules.Shipments.Application.Shipments.GetShipmentById;

public sealed record GetShipmentByIdQuery(Guid ShipmentId, Guid? CustomerId = null) : IQuery<ShipmentResponse>;
