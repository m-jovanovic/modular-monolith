using System.Data.Common;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Npgsql;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;

namespace ModularMonolith.Modules.Inventory.Features.Movements;

public sealed record GetStockMovementsQuery(Guid? ProductId = null, int Limit = 50);

public sealed record StockMovementResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string MovementType,
    int QuantityDelta,
    string Reference,
    DateTime OccurredAtUtc);

internal sealed class GetStockMovementsQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<IReadOnlyCollection<StockMovementResponse>>> Handle(
        GetStockMovementsQuery query,
        CancellationToken cancellationToken = default)
    {
        int limit = Math.Clamp(query.Limit, 1, 200);
        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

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
            ORDER BY m.occurred_at_utc DESC, m.sku ASC, m.movement_type ASC
            LIMIT @Limit
            """;

        StockMovementResponse[] movements = (await connection.QueryAsync<StockMovementResponse>(
            sql,
            new { query.ProductId, Limit = limit })).ToArray();

        return Result.Success<IReadOnlyCollection<StockMovementResponse>>(movements);
    }
}

internal static class GetStockMovementsEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/movements", async (
            Guid? productId,
            int? limit,
            GetStockMovementsQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<StockMovementResponse>> result =
                await handler.Handle(new GetStockMovementsQuery(productId, limit ?? 50), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadInventory)
        .WithTags(Tags.Inventory);
    }
}
