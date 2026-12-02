using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Inventory.IntegrationEvents;

public sealed record ReservedOrderLineContract(
    Guid ProductId,
    string Sku,
    string ProductName,
    int Quantity);

public sealed record OrderStockReservedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<ReservedOrderLineContract> ReservedItems) : IntegrationEvent(Id, OccurredOnUtc);

public sealed record OrderStockRejectedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid OrderId,
    string OrderNumber,
    string Reason) : IntegrationEvent(Id, OccurredOnUtc);

public sealed record LowStockDetectedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid ProductId,
    string Sku,
    string ProductName,
    int AvailableQuantity,
    int ReorderThreshold) : IntegrationEvent(Id, OccurredOnUtc);
