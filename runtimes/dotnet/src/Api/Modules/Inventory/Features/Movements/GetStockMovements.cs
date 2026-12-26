using System.Data.Common;
using Dapper;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using Npgsql;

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
        string where = SqlFilters.Where(query.ProductId is null ? null : "m.product_id = @ProductId");

        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        StockMovementResponse[] movements = (await connection.QueryAsync<StockMovementResponse>(new CommandDefinition(
            Sql(where),
            new { query.ProductId, Limit = limit },
            cancellationToken: cancellationToken))).ToArray();

        return Result.Success<IReadOnlyCollection<StockMovementResponse>>(movements);
    }

    private static string Sql(string where) =>
        $"""
        SELECT
            m.id, m.product_id, m.sku, m.movement_type, m.quantity_delta, m.reference, m.occurred_at_utc
        FROM inventory.stock_movements m
        {where}
        ORDER BY m.occurred_at_utc DESC, m.sku ASC, m.movement_type ASC
        LIMIT @Limit
        """;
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
