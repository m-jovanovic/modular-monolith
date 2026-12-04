namespace Orbit.Modules.Inventory.Application.Reservations.ReserveOrderStock;

public sealed record ReserveOrderStockLine(Guid ProductId, string Sku, string ProductName, int Quantity);
