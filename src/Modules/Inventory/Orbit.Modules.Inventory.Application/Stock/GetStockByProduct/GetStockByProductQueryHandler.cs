using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.Application.Stock.GetStockItems;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Application.Stock.GetStockByProduct;

internal sealed class GetStockByProductQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetStockByProductQuery, StockItemResponse>
{
    public async Task<Result<StockItemResponse>> Handle(
        GetStockByProductQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                s.id AS Id,
                s.product_id AS ProductId,
                s.sku AS Sku,
                s.product_name AS ProductName,
                s.quantity_on_hand AS QuantityOnHand,
                s.quantity_reserved AS QuantityReserved,
                (s.quantity_on_hand - s.quantity_reserved) AS AvailableQuantity,
                s.reorder_threshold AS ReorderThreshold,
                ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) AS IsLowStock,
                s.is_discontinued AS IsDiscontinued,
                s.updated_at_utc AS UpdatedAtUtc
            FROM inventory.stock_items s
            WHERE s.product_id = @ProductId
            """;

        StockItemResponse? item = await connection.QuerySingleOrDefaultAsync<StockItemResponse>(sql, query);
        return item is null
            ? Result.Failure<StockItemResponse>(InventoryErrors.StockItemNotFound(query.ProductId))
            : item;
    }
}
