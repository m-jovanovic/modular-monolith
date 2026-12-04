using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Catalog.Application.Products.CreateProduct;

public sealed record CreateProductCommand(
    Guid CategoryId,
    string Sku,
    string Name,
    string Description,
    decimal UnitPrice,
    string Currency,
    int WeightGrams,
    int InitialStockQuantity,
    int ReorderThreshold,
    bool PublishImmediately) : ICommand<Guid>;
