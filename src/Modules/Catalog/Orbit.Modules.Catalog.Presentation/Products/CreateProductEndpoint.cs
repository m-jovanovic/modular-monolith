using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Catalog.Application.Products.CreateProduct;

namespace Orbit.Modules.Catalog.Presentation.Products;

internal sealed class CreateProductEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/catalog/products", async (
            Request request,
            ICommandHandler<CreateProductCommand, Guid> handler,
            CancellationToken cancellationToken) =>
        {
            Result<Guid> result = await handler.Handle(
                new CreateProductCommand(
                    request.CategoryId,
                    request.Sku,
                    request.Name,
                    request.Description ?? string.Empty,
                    request.UnitPrice,
                    request.Currency ?? "USD",
                    request.WeightGrams,
                    request.InitialStockQuantity,
                    request.ReorderThreshold,
                    request.PublishImmediately),
                cancellationToken);

            return result.Match(
                id => Results.Created($"/api/catalog/products/{id}", new { productId = id }),
                ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyCatalog)
        .WithTags(Tags.Catalog);
    }

    internal sealed record Request(
        Guid CategoryId,
        string Sku,
        string Name,
        string? Description,
        decimal UnitPrice,
        string? Currency,
        int WeightGrams,
        int InitialStockQuantity = 0,
        int ReorderThreshold = 5,
        bool PublishImmediately = true);
}
