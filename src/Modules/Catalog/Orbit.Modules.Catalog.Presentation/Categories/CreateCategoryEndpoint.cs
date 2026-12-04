using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Catalog.Application.Categories.CreateCategory;

namespace Orbit.Modules.Catalog.Presentation.Categories;

internal sealed class CreateCategoryEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/catalog/categories", async (
            Request request,
            ICommandHandler<CreateCategoryCommand, Guid> handler,
            CancellationToken cancellationToken) =>
        {
            Result<Guid> result = await handler.Handle(
                new CreateCategoryCommand(request.Slug, request.Name, request.Description ?? string.Empty),
                cancellationToken);

            return result.Match(
                id => Results.Created($"/api/catalog/categories/{id}", new { categoryId = id }),
                ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyCatalog)
        .WithTags(Tags.Catalog);
    }

    internal sealed record Request(string Slug, string Name, string? Description);
}
