using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.Stock.AdjustStock;

public sealed record AdjustStockCommand(
    Guid ProductId,
    int QuantityDelta,
    int? ReorderThreshold,
    string Reason) : ICommand;
