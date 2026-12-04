using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Catalog.Application.Products.PublishProduct;

namespace Orbit.Modules.Catalog.Presentation.Products;

internal sealed class PublishProductEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/catalog/products/{id:guid}/publish", async (
            Guid id,
            ICommandHandler<PublishProductCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(new PublishProductCommand(id), cancellationToken);
            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyCatalog)
        .WithTags(Tags.Catalog);
    }
}
