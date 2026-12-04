using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Inventory.Application.Stock.AdjustStock;

namespace Orbit.Modules.Inventory.Presentation.Stock;

internal sealed class AdjustStockEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPut("api/inventory/stock/{productId:guid}/adjust", async (
            Guid productId,
            Request request,
            ICommandHandler<AdjustStockCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new AdjustStockCommand(productId, request.QuantityDelta, request.ReorderThreshold, request.Reason),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyInventory)
        .WithTags(Tags.Inventory);
    }

    internal sealed record Request(int QuantityDelta, int? ReorderThreshold, string Reason);
}
