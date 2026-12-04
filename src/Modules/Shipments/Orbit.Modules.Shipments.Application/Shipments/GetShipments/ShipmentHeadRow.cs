namespace Orbit.Modules.Shipments.Application.Shipments.GetShipments;

internal sealed class ShipmentHeadRow
{
    public Guid Id { get; init; }
    public string ShipmentNumber { get; init; } = string.Empty;
    public Guid OrderId { get; init; }
    public string OrderNumber { get; init; } = string.Empty;
    public string RecipientName { get; init; } = string.Empty;
    public string ShippingStreet { get; init; } = string.Empty;
    public string ShippingCity { get; init; } = string.Empty;
    public string ShippingCountry { get; init; } = string.Empty;
    public string ShippingPostalCode { get; init; } = string.Empty;
    public string Status { get; init; } = string.Empty;
    public string? Carrier { get; init; }
    public string? TrackingCode { get; init; }
    public DateTime CreatedAtUtc { get; init; }
    public DateTime? DispatchedAtUtc { get; init; }
    public DateTime? DeliveredAtUtc { get; init; }

    public ShipmentResponse ToResponse(IReadOnlyCollection<ShipmentItemResponse> items) =>
        new(
            Id,
            ShipmentNumber,
            OrderId,
            OrderNumber,
            RecipientName,
            ShippingStreet,
            ShippingCity,
            ShippingCountry,
            ShippingPostalCode,
            Status,
            Carrier,
            TrackingCode,
            CreatedAtUtc,
            DispatchedAtUtc,
            DeliveredAtUtc,
            items);
}
