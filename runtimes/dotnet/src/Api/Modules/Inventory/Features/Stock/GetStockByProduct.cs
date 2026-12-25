using System.Data.Common;
using Dapper;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Inventory.Domain.Stock;
using Npgsql;

namespace ModularMonolith.Modules.Inventory.Features.Stock;

public sealed record GetStockByProductQuery(Guid ProductId);

internal sealed class GetStockByProductQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<StockItemResponse>> Handle(
        GetStockByProductQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                s.id, s.product_id, s.sku, s.product_name, s.quantity_on_hand, s.quantity_reserved,
                (s.quantity_on_hand - s.quantity_reserved) AS available_quantity, s.reorder_threshold,
                ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) AS is_low_stock,
                s.is_discontinued, s.updated_at_utc
            FROM inventory.stock_items s
            WHERE s.product_id = @ProductId
            """;

        StockItemResponse? item = await connection.QuerySingleOrDefaultAsync<StockItemResponse>(
            new CommandDefinition(sql, query, cancellationToken: cancellationToken));
        return item is null
            ? Result.Failure<StockItemResponse>(InventoryErrors.StockItemNotFound(query.ProductId))
            : item;
    }
}

internal static class GetStockByProductEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/stock/{productId:guid}", async (
            Guid productId,
            GetStockByProductQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<StockItemResponse> result =
                await handler.Handle(new GetStockByProductQuery(productId), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Inventory);
    }
}
