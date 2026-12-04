using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Shipments.Application.Shipments.GetShipments;

public sealed record GetShipmentsQuery(string? Status = null) : IQuery<IReadOnlyCollection<ShipmentResponse>>;
