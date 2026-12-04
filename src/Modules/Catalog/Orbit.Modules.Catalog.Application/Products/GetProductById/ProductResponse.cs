namespace Orbit.Modules.Catalog.Application.Products.GetProductById;

public sealed record ProductResponse(
    Guid Id,
    Guid CategoryId,
    string CategoryName,
    string Sku,
    string Name,
    string Description,
    decimal UnitPrice,
    string Currency,
    int WeightGrams,
    int InitialStockQuantity,
    int ReorderThreshold,
    string Status,
    DateTime CreatedAtUtc,
    DateTime UpdatedAtUtc);
