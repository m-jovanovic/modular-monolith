using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Catalog.Application.Categories.GetCategories;

namespace Orbit.Modules.Catalog.Presentation.Categories;

internal sealed class GetCategoriesEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/catalog/categories", async (
            IQueryHandler<GetCategoriesQuery, IReadOnlyCollection<CategoryResponse>> handler,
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
