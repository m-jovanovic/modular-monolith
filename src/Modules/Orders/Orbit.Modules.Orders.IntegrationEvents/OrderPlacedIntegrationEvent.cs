using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Orders.IntegrationEvents;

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
    IReadOnlyCollection<OrderLineItemContract> Items,
    string? RecipientName = null) : IntegrationEvent(Id, OccurredOnUtc);
