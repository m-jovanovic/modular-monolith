namespace Orbit.Modules.Inventory.Application.PurchaseOrders.GetPurchaseOrders;

public sealed record PurchaseOrderResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string ProductName,
    string Supplier,
    int OrderedQuantity,
    int ReceivedQuantity,
    string Status,
    DateTime CreatedAtUtc,
    DateTime UpdatedAtUtc);
