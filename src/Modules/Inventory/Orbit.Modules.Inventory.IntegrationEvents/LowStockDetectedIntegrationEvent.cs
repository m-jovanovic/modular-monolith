using Orbit.Common.Application.EventBus;

namespace Orbit.Modules.Inventory.IntegrationEvents;

public sealed record LowStockDetectedIntegrationEvent(
    Guid Id,
    DateTime OccurredOnUtc,
    Guid ProductId,
    string Sku,
    string ProductName,
    int AvailableQuantity,
    int ReorderThreshold) : IntegrationEvent(Id, OccurredOnUtc);
