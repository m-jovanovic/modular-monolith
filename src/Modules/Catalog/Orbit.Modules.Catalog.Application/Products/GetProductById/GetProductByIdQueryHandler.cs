using System.Data.Common;
using Dapper;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Catalog.Domain.Products;

namespace Orbit.Modules.Catalog.Application.Products.GetProductById;

internal sealed class GetProductByIdQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetProductByIdQuery, ProductResponse>
{
    public async Task<Result<ProductResponse>> Handle(
        GetProductByIdQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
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
            WHERE p.id = @ProductId
            """;

        ProductResponse? product = await connection.QuerySingleOrDefaultAsync<ProductResponse>(sql, query);
        return product is null
            ? Result.Failure<ProductResponse>(CatalogErrors.ProductNotFound(query.ProductId))
            : product;
    }
}
