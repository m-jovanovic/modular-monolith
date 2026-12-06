using System.Data.Common;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Npgsql;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;

namespace ModularMonolith.Modules.Catalog.Features.Products;

public sealed record SearchProductsQuery(
    string? SearchTerm,
    Guid? CategoryId,
    string? Status,
    int Page = 1,
    int PageSize = 25);

internal sealed class SearchProductsQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<PagedList<ProductResponse>>> Handle(
        SearchProductsQuery query,
        CancellationToken cancellationToken = default)
    {
        int page = Math.Max(1, query.Page);
        int pageSize = Math.Clamp(query.PageSize, 1, 100);
        int offset = (page - 1) * pageSize;

        string? searchPattern = string.IsNullOrWhiteSpace(query.SearchTerm)
            ? null
            : $"%{query.SearchTerm.Trim()}%";

        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT COUNT(*)::int
            FROM catalog.products p
            WHERE (@CategoryId IS NULL OR p.category_id = @CategoryId)
              AND (@Status IS NULL OR p.status = @Status)
              AND (@SearchPattern IS NULL OR p.name ILIKE @SearchPattern OR p.sku ILIKE @SearchPattern);

            SELECT
                p.id AS Id,
                p.category_id AS CategoryId,
                c.name AS CategoryName,
                p.sku AS Sku,
                p.name AS Name,
                p.description AS Description,
                p.unit_price AS UnitPrice,
                p.currency AS Currency,
                p.weight_grams AS WeightGrams,
                p.initial_stock_quantity AS InitialStockQuantity,
                p.reorder_threshold AS ReorderThreshold,
                p.status AS Status,
                p.created_at_utc AS CreatedAtUtc,
                p.updated_at_utc AS UpdatedAtUtc
            FROM catalog.products p
            JOIN catalog.categories c ON c.id = p.category_id
            WHERE (@CategoryId IS NULL OR p.category_id = @CategoryId)
              AND (@Status IS NULL OR p.status = @Status)
              AND (@SearchPattern IS NULL OR p.name ILIKE @SearchPattern OR p.sku ILIKE @SearchPattern)
            ORDER BY p.created_at_utc DESC
            LIMIT @PageSize OFFSET @Offset;
            """;

        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(
            sql,
            new
            {
                query.CategoryId,
                Status = string.IsNullOrWhiteSpace(query.Status) ? null : query.Status.Trim(),
                SearchPattern = searchPattern,
                PageSize = pageSize,
                Offset = offset
            });

        int totalCount = await multi.ReadSingleAsync<int>();
        ProductResponse[] items = (await multi.ReadAsync<ProductResponse>()).ToArray();

        return new PagedList<ProductResponse>(items, page, pageSize, totalCount);
    }
}

internal static class SearchProductsEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/catalog/products", async (
            string? search,
            Guid? categoryId,
            string? status,
            int? page,
            int? pageSize,
            SearchProductsQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<PagedList<ProductResponse>> result = await handler.Handle(
                new SearchProductsQuery(search, categoryId, status, page ?? 1, pageSize ?? 25),
                cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Catalog);
    }
}
