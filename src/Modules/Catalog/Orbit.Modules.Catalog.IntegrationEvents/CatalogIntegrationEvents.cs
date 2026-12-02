using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Catalog.IntegrationEvents;

public sealed record ProductPublishedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid ProductId,
    string Sku,
    string Name,
    decimal UnitPrice,
    string Currency,
    int InitialStockQuantity,
    int ReorderThreshold) : IntegrationEvent(Id, OccurredOnUtc);

public sealed record ProductPriceUpdatedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid ProductId,
    string Sku,
    decimal PreviousUnitPrice,
    decimal NewUnitPrice,
    string Currency) : IntegrationEvent(Id, OccurredOnUtc);

public sealed record ProductDiscontinuedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid ProductId,
    string Sku) : IntegrationEvent(Id, OccurredOnUtc);
