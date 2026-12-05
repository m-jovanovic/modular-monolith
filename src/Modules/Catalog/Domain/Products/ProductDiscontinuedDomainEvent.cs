using Orbit.Common.Domain;

namespace Orbit.Modules.Catalog.Domain.Products;

public sealed record ProductDiscontinuedDomainEvent(Guid ProductId, string Sku) : DomainEvent;
