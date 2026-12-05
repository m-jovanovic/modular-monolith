using Orbit.Common.EventBus;

namespace Orbit.Modules.Inventory.Contracts;

public sealed record OrderStockRejectedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid OrderId,
    string OrderNumber,
    string Reason) : IntegrationEvent(Id, OccurredOnUtc);
