namespace Orbit.Modules.Inventory.Application.Stock.GetStockItems;

public sealed record StockItemResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string ProductName,
    int QuantityOnHand,
    int QuantityReserved,
    int AvailableQuantity,
    int ReorderThreshold,
    bool IsLowStock,
    bool IsDiscontinued,
    DateTime UpdatedAtUtc);
