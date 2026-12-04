namespace Orbit.Modules.Orders.IntegrationEvents;

public sealed record OrderLineItemContract(
    Guid ProductId,
    string Sku,
    string ProductName,
    int Quantity,
    decimal UnitPrice);
