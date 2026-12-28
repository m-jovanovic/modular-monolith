using System.Data;
using System.Data.Common;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using ModularMonolith.Common;
using ModularMonolith.Common.Database;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using Npgsql;

namespace ModularMonolith.Modules.Inventory.Features.Stock;

public sealed record GetStockItemsQuery(
    bool LowStockOnly = false,
    int Page = 1,
    int PageSize = Paging.DefaultPageSize,
    string? SearchTerm = null,
    string? Status = null,
    bool LowStockFirst = false);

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
    public async Task<Result<PagedList<StockItemResponse>>> Handle(
        GetStockItemsQuery query,
        CancellationToken cancellationToken = default)
    {
        (int page, int pageSize, long offset) = Paging.Normalize(query.Page, query.PageSize);
        string? searchPattern = string.IsNullOrWhiteSpace(query.SearchTerm)
            ? null
            : $"%{query.SearchTerm.Trim()}%";
        string? status = string.IsNullOrWhiteSpace(query.Status) ? null : query.Status.Trim();
        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);
        await using DbTransaction transaction = await connection.BeginTransactionAsync(IsolationLevel.RepeatableRead, cancellationToken);

        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(new CommandDefinition(
            Sql(
                SqlFilters.Where(
                    query.LowStockOnly ? IsLowStock : null,
                    status is null ? null : $"{StockStatus} = @Status",
                    searchPattern is null ? null : "(s.sku || ' ' || s.product_name) COLLATE pg_c_utf8 ILIKE @SearchPattern"),
                query.LowStockFirst ? $"{IsLowStock} DESC, s.product_name ASC, s.sku ASC" : "s.sku ASC"),
            new { Status = status, SearchPattern = searchPattern, PageSize = pageSize, Offset = offset },
            transaction,
            cancellationToken: cancellationToken));
        int totalCount = await multi.ReadSingleAsync<int>();
        StockItemResponse[] items = (await multi.ReadAsync<StockItemResponse>()).ToArray();
        await transaction.CommitAsync(cancellationToken);
        return new PagedList<StockItemResponse>(items, page, pageSize, totalCount);
    }

    private const string IsLowStock =
        "((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued)";

    internal const string SelectSql =
        $"""
        SELECT
            s.id, s.product_id, s.sku, s.product_name, s.quantity_on_hand, s.quantity_reserved,
            (s.quantity_on_hand - s.quantity_reserved) AS available_quantity, s.reorder_threshold,
            {IsLowStock} AS is_low_stock,
            s.is_discontinued, s.updated_at_utc
        FROM inventory.stock_items s
        """;

    /// <summary>Each item has one status. <see cref="IsLowStock"/> also covers what is out of stock.</summary>
    private const string StockStatus =
        """
        (CASE WHEN s.is_discontinued THEN 'Discontinued'
              WHEN s.quantity_on_hand = s.quantity_reserved THEN 'OutOfStock'
              WHEN s.quantity_on_hand - s.quantity_reserved <= s.reorder_threshold THEN 'LowStock'
              ELSE 'InStock' END)
        """;

    private static string Sql(string where, string orderBy) =>
        $"""
        SELECT COUNT(*)::int
        FROM inventory.stock_items s
        {where};

        {SelectSql}
        {where}
        ORDER BY {orderBy}
        LIMIT @PageSize OFFSET @Offset
        """;
}

internal static class GetStockItemsEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/stock", async (
            bool? lowStockOnly,
            string? status,
            string? search,
            bool? lowStockFirst,
            int? page,
            int? pageSize,
            GetStockItemsQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<PagedList<StockItemResponse>> result = await handler.Handle(
                new GetStockItemsQuery(lowStockOnly ?? false, page ?? 1, pageSize ?? Paging.DefaultPageSize, search, status, lowStockFirst ?? false),
                cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Inventory);
    }
}
