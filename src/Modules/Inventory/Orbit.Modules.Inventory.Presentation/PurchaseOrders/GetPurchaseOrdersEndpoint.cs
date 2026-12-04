using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Inventory.Application.PurchaseOrders.GetPurchaseOrders;

namespace Orbit.Modules.Inventory.Presentation.PurchaseOrders;

internal sealed class GetPurchaseOrdersEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/inventory/purchase-orders", async (
            IQueryHandler<GetPurchaseOrdersQuery, IReadOnlyCollection<PurchaseOrderResponse>> handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<PurchaseOrderResponse>> result = await handler.Handle(
                new GetPurchaseOrdersQuery(), cancellationToken);
            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyInventory)
        .WithTags(Tags.Inventory);
    }
}
