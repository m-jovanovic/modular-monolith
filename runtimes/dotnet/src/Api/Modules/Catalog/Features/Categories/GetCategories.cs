using System.Data.Common;
using Dapper;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using Npgsql;

namespace ModularMonolith.Modules.Catalog.Features.Categories;

public sealed record GetCategoriesQuery;

public sealed record CategoryResponse(
    Guid Id,
    string Slug,
    string Name,
    string Description,
    int ProductCount,
    DateTime CreatedAtUtc);

internal sealed class GetCategoriesQueryHandler(NpgsqlDataSource dataSource)
{
    public async Task<Result<IReadOnlyCollection<CategoryResponse>>> Handle(
        GetCategoriesQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                c.id AS Id,
                c.slug AS Slug,
                c.name AS Name,
                c.description AS Description,
                COALESCE(p.product_count, 0) AS ProductCount,
                c.created_at_utc AS CreatedAtUtc
            FROM catalog.categories c
            LEFT JOIN (
                SELECT category_id, COUNT(*)::int AS product_count
                FROM catalog.products
                GROUP BY category_id
            ) p ON p.category_id = c.id
            ORDER BY c.name ASC
            """;

        CategoryResponse[] categories = (await connection.QueryAsync<CategoryResponse>(
            new CommandDefinition(sql, cancellationToken: cancellationToken))).ToArray();
        return Result.Success<IReadOnlyCollection<CategoryResponse>>(categories);
    }
}

internal static class GetCategoriesEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/catalog/categories", async (
            GetCategoriesQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<CategoryResponse>> result =
                await handler.Handle(new GetCategoriesQuery(), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Catalog);
    }
}
