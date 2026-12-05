using Orbit.Common.EventBus;

namespace Orbit.Modules.Catalog.Contracts;

public sealed record ProductDiscontinuedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid ProductId,
    string Sku) : IntegrationEvent(Id, OccurredOnUtc);
