namespace Orbit.Modules.Inventory.Application.Movements.GetStockMovements;

public sealed record StockMovementResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string MovementType,
    int QuantityDelta,
    string Reference,
    DateTime OccurredAtUtc);
