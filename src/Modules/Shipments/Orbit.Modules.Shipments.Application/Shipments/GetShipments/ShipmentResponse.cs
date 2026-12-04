namespace Orbit.Modules.Shipments.Application.Shipments.GetShipments;

public sealed record ShipmentResponse(
    Guid Id,
    string ShipmentNumber,
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    string Status,
    string? Carrier,
    string? TrackingCode,
    DateTime CreatedAtUtc,
    DateTime? DispatchedAtUtc,
    DateTime? DeliveredAtUtc,
    IReadOnlyCollection<ShipmentItemResponse> Items);
