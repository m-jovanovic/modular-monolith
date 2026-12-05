using Orbit.Common.Domain;

namespace Orbit.Modules.Inventory.Domain.Stock;

public sealed record LowStockDetectedDomainEvent(
    Guid ProductId,
    string Sku,
    string ProductName,
    int AvailableQuantity,
    int ReorderThreshold) : DomainEvent;
