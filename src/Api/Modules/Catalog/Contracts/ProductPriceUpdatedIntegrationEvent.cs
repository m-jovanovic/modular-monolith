using Orbit.Common.EventBus;

namespace Orbit.Modules.Catalog.Contracts;

public sealed record ProductPriceUpdatedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid ProductId,
    string Sku,
    decimal PreviousUnitPrice,
    decimal NewUnitPrice,
    string Currency) : IntegrationEvent(Id, OccurredOnUtc);
