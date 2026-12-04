using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Catalog.IntegrationEvents;

public sealed record ProductDiscontinuedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid ProductId,
    string Sku) : IntegrationEvent(Id, OccurredOnUtc);
