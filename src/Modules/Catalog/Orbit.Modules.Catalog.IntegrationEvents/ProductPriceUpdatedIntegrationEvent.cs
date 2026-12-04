using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Catalog.IntegrationEvents;

public sealed record ProductPriceUpdatedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid ProductId,
    string Sku,
    decimal PreviousUnitPrice,
    decimal NewUnitPrice,
    string Currency) : IntegrationEvent(Id, OccurredOnUtc);
