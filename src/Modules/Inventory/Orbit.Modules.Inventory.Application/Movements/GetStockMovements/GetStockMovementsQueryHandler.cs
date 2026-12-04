using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;

namespace Orbit.Modules.Inventory.Application.Movements.GetStockMovements;

internal sealed class GetStockMovementsQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetStockMovementsQuery, IReadOnlyCollection<StockMovementResponse>>
{
    public async Task<Result<IReadOnlyCollection<StockMovementResponse>>> Handle(
        GetStockMovementsQuery query,
        CancellationToken cancellationToken = default)
    {
        int limit = Math.Clamp(query.Limit, 1, 200);
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                m.id AS Id,
                m.product_id AS ProductId,
                m.sku AS Sku,
                m.movement_type AS MovementType,
                m.quantity_delta AS QuantityDelta,
                m.reference AS Reference,
                m.occurred_at_utc AS OccurredAtUtc
            FROM inventory.stock_movements m
            WHERE (@ProductId IS NULL OR m.product_id = @ProductId)
            ORDER BY m.occurred_at_utc DESC
            LIMIT @Limit
            """;

        StockMovementResponse[] movements = (await connection.QueryAsync<StockMovementResponse>(
            sql,
            new { query.ProductId, Limit = limit })).ToArray();

        return Result.Success<IReadOnlyCollection<StockMovementResponse>>(movements);
    }
}
