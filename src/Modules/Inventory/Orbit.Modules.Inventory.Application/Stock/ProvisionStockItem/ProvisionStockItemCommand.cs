using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.Stock.ProvisionStockItem;

public sealed record ProvisionStockItemCommand(
    Guid ProductId,
    string Sku,
    string ProductName,
    int InitialQuantity,
    int ReorderThreshold) : ICommand;
