using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;

namespace Orbit.Modules.Inventory.Application.Stock.GetStockItems;

internal sealed class GetStockItemsQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetStockItemsQuery, IReadOnlyCollection<StockItemResponse>>
{
    public async Task<Result<IReadOnlyCollection<StockItemResponse>>> Handle(
        GetStockItemsQuery query,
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
            WHERE (NOT @LowStockOnly OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))
            ORDER BY s.sku ASC
            """;

        StockItemResponse[] items = (await connection.QueryAsync<StockItemResponse>(sql, query)).ToArray();
        return Result.Success<IReadOnlyCollection<StockItemResponse>>(items);
    }
}
