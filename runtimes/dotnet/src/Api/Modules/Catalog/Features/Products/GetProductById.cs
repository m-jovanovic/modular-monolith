using System.Data.Common;
using Dapper;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Catalog.Domain.Products;
using Npgsql;

namespace ModularMonolith.Modules.Catalog.Features.Products;

public sealed record GetProductByIdQuery(Guid ProductId);

public sealed record ProductResponse(
    Guid Id,
    Guid CategoryId,
    string CategoryName,
    string Sku,
    string Name,
    string Description,
    decimal UnitPrice,
    string Currency,
    int WeightGrams,
    string Status,
    DateTime CreatedAtUtc,
    DateTime UpdatedAtUtc);

internal sealed class GetProductByIdQueryHandler(NpgsqlDataSource dataSource)
{
    internal const string Columns =
        """
        p.id, p.category_id, c.name AS category_name, p.sku, p.name, p.description, p.unit_price,
        p.currency, p.weight_grams, p.status, p.created_at_utc, p.updated_at_utc
        """;

    public async Task<Result<ProductResponse>> Handle(
        GetProductByIdQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dataSource.OpenConnectionAsync(cancellationToken);

        const string sql =
            $"""
            SELECT {Columns}
            FROM catalog.products p
            JOIN catalog.categories c ON c.id = p.category_id
            WHERE p.id = @ProductId
            """;

        ProductResponse? product = await connection.QuerySingleOrDefaultAsync<ProductResponse>(
            new CommandDefinition(sql, query, cancellationToken: cancellationToken));
        return product is null
            ? Result.Failure<ProductResponse>(CatalogErrors.ProductNotFound(query.ProductId))
            : product;
    }
}

internal static class GetProductByIdEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/catalog/products/{id:guid}", async (
            Guid id,
            GetProductByIdQueryHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result<ProductResponse> result = await handler.Handle(new GetProductByIdQuery(id), cancellationToken);
            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .AllowAnonymous()
        .WithTags(Tags.Catalog);
    }
}
