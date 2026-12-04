namespace Orbit.Modules.Shipments.Application.Shipments.GetShipments;

public sealed record ShipmentItemResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string ProductName,
    int Quantity);
