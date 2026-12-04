using Orbit.Common.Application.Messaging;

namespace Orbit.Modules.Inventory.Application.Stock.GetStockItems;

public sealed record GetStockItemsQuery(bool LowStockOnly = false) : IQuery<IReadOnlyCollection<StockItemResponse>>;
