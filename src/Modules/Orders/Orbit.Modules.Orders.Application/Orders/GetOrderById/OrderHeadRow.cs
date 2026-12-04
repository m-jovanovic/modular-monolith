namespace Orbit.Modules.Orders.Application.Orders.GetOrderById;

internal sealed class OrderHeadRow
{
    public Guid Id { get; init; }
    public string OrderNumber { get; init; } = string.Empty;
    public Guid CustomerId { get; init; }
    public string CustomerName { get; init; } = string.Empty;
    public string CustomerEmail { get; init; } = string.Empty;
    public string ShippingStreet { get; init; } = string.Empty;
    public string ShippingCity { get; init; } = string.Empty;
    public string ShippingCountry { get; init; } = string.Empty;
    public string ShippingPostalCode { get; init; } = string.Empty;
    public string Currency { get; init; } = "USD";
    public decimal TotalAmount { get; init; }
    public string Status { get; init; } = string.Empty;
    public string? Carrier { get; init; }
    public string? TrackingCode { get; init; }
    public string? RejectionReason { get; init; }
    public string? CancellationReason { get; init; }
    public DateTime CreatedAtUtc { get; init; }
    public DateTime UpdatedAtUtc { get; init; }

    public OrderResponse ToResponse(IReadOnlyCollection<OrderItemResponse> items) =>
        new(
            Id,
            OrderNumber,
            CustomerId,
            CustomerName,
            CustomerEmail,
            ShippingStreet,
            ShippingCity,
            ShippingCountry,
            ShippingPostalCode,
            Currency,
            TotalAmount,
            Status,
            Carrier,
            TrackingCode,
            RejectionReason,
            CancellationReason,
            CreatedAtUtc,
            UpdatedAtUtc,
            items);
}
