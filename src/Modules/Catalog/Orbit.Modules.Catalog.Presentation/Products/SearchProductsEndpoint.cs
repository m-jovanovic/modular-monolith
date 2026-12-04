using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Application.Paging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Catalog.Application.Products.GetProductById;
using Orbit.Modules.Catalog.Application.Products.SearchProducts;

namespace Orbit.Modules.Catalog.Presentation.Products;

internal sealed class SearchProductsEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/catalog/products", async (
            string? search,
            Guid? categoryId,
            string? status,
            int? page,
            int? pageSize,
            IQueryHandler<SearchProductsQuery, PagedList<ProductResponse>> handler,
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
