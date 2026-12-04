namespace Orbit.Modules.Orders.Application.Orders.GetOrderById;

public sealed record OrderResponse(
    Guid Id,
    string OrderNumber,
    Guid CustomerId,
    string CustomerName,
    string CustomerEmail,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    string Currency,
    decimal TotalAmount,
    string Status,
    string? Carrier,
    string? TrackingCode,
    string? RejectionReason,
    string? CancellationReason,
    DateTime CreatedAtUtc,
    DateTime UpdatedAtUtc,
    IReadOnlyCollection<OrderItemResponse> Items);
