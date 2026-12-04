using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Inventory.IntegrationEvents;

public sealed record OrderStockRejectedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid OrderId,
    string OrderNumber,
    string Reason) : IntegrationEvent(Id, OccurredOnUtc);
