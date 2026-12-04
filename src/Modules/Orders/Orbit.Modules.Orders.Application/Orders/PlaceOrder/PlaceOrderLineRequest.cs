namespace Orbit.Modules.Orders.Application.Orders.PlaceOrder;

public sealed record PlaceOrderLineRequest(Guid ProductId, int Quantity);
