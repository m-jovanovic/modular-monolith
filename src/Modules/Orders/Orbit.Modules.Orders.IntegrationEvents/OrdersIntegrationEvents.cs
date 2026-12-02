using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Orders.IntegrationEvents;

public sealed record OrderLineItemContract(
    Guid ProductId,
    string Sku,
    string ProductName,
    int Quantity,
    decimal UnitPrice);

public sealed record OrderPlacedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid OrderId,
    string OrderNumber,
    Guid CustomerId,
    string CustomerName,
    string CustomerEmail,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<OrderLineItemContract> Items) : IntegrationEvent(Id, OccurredOnUtc);

public sealed record OrderCancelledIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid OrderId,
    string OrderNumber,
    string Reason) : IntegrationEvent(Id, OccurredOnUtc);
