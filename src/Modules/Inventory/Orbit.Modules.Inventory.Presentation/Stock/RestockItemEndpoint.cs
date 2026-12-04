using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Inventory.Application.Stock.RestockItem;

namespace Orbit.Modules.Inventory.Presentation.Stock;

internal sealed class RestockItemEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/inventory/stock/{productId:guid}/restock", async (
            Guid productId,
            Request request,
            ICommandHandler<RestockItemCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new RestockItemCommand(productId, request.Quantity, request.Reference ?? string.Empty),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyInventory)
        .WithTags(Tags.Inventory);
    }

    internal sealed record Request(int Quantity, string? Reference);
}
