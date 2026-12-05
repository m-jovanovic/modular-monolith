using System.Data.Common;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Npgsql;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;

namespace ModularMonolith.Modules.Inventory.Features.Stock;

public sealed record GetStockItemsQuery(bool LowStockOnly = false);

public sealed record StockItemResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string ProductName,
    int QuantityOnHand,
    int QuantityReserved,
    int AvailableQuantity,
    int ReorderThreshold,
    bool IsLowStock,
    bool IsDiscontinued,
    DateTime UpdatedAtUtc);

internal sealed class GetStockItemsQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<IReadOnlyCollection<StockItemResponse>>> Handle(
        GetStockItemsQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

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

internal static class GetStockItemsEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/stock", async (
            bool? lowStockOnly,
            GetStockItemsQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<StockItemResponse>> result =
                await handler.Handle(new GetStockItemsQuery(lowStockOnly ?? false), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Inventory);
    }
}
