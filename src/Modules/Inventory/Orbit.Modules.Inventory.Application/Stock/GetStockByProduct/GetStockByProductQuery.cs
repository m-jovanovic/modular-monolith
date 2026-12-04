using Orbit.Common.Application.Messaging;
using Orbit.Modules.Inventory.Application.Stock.GetStockItems;

namespace Orbit.Modules.Inventory.Application.Stock.GetStockByProduct;

public sealed record GetStockByProductQuery(Guid ProductId) : IQuery<StockItemResponse>;
