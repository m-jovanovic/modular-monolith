using Orbit.Common.Domain;

namespace Orbit.Modules.Catalog.Domain.Products;

public sealed record ProductPublishedDomainEvent(
    Guid ProductId,
    string Sku,
    string Name,
    decimal UnitPrice,
    string Currency,
    int InitialStockQuantity,
    int ReorderThreshold) : DomainEvent;
