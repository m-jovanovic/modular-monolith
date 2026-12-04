using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Orders.Application.Orders.PlaceOrder;

public sealed record PlaceOrderCommand(
    Guid CustomerId,
    string? FallbackEmail,
    string? FallbackCustomerName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<PlaceOrderLineRequest> Items) : ICommand<Guid>;
