using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;

namespace Orbit.Modules.Catalog.Application.Categories.GetCategories;

internal sealed class GetCategoriesQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetCategoriesQuery, IReadOnlyCollection<CategoryResponse>>
{
    public async Task<Result<IReadOnlyCollection<CategoryResponse>>> Handle(
        GetCategoriesQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                c.id AS Id,
                c.slug AS Slug,
                c.name AS Name,
                c.description AS Description,
                COUNT(p.id)::int AS ProductCount,
                c.created_at_utc AS CreatedAtUtc
            FROM catalog.categories c
            LEFT JOIN catalog.products p ON p.category_id = c.id
            GROUP BY c.id, c.slug, c.name, c.description, c.created_at_utc
            ORDER BY c.name ASC
            """;

        CategoryResponse[] categories = (await connection.QueryAsync<CategoryResponse>(sql)).ToArray();
        return Result.Success<IReadOnlyCollection<CategoryResponse>>(categories);
    }
}
