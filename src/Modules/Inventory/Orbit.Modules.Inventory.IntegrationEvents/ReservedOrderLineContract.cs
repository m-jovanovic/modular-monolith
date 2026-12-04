namespace Orbit.Modules.Inventory.IntegrationEvents;

public sealed record ReservedOrderLineContract(
    Guid ProductId,
    string Sku,
    string ProductName,
    int Quantity);
