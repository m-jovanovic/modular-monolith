using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Inventory.Application.PurchaseOrders.CreatePurchaseOrder;

namespace Orbit.Modules.Inventory.Presentation.PurchaseOrders;

internal sealed class CreatePurchaseOrderEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/inventory/purchase-orders", async (
            Request request,
            ICommandHandler<CreatePurchaseOrderCommand, Guid> handler,
            CancellationToken cancellationToken) =>
        {
            Result<Guid> result = await handler.Handle(
                new CreatePurchaseOrderCommand(request.ProductId, request.Supplier?.Trim() ?? string.Empty, request.Quantity), cancellationToken);
            return result.Match(id => Results.Created("/api/inventory/purchase-orders", new { purchaseOrderId = id }), ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyInventory)
        .WithTags(Tags.Inventory);
    }

    internal sealed record Request(Guid ProductId, string? Supplier, int Quantity);
}
