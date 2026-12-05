using Orbit.Common.Domain;

namespace Orbit.Modules.Catalog.Domain.Products;

public sealed record ProductPriceUpdatedDomainEvent(
    Guid ProductId,
    string Sku,
    decimal PreviousUnitPrice,
    decimal NewUnitPrice,
    string Currency) : DomainEvent;
