using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Inventory.Application.PurchaseOrders.ReceivePurchaseOrder;

namespace Orbit.Modules.Inventory.Presentation.PurchaseOrders;

internal sealed class ReceivePurchaseOrderEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/inventory/purchase-orders/{id:guid}/receive", async (
            Guid id,
            Request request,
            ICommandHandler<ReceivePurchaseOrderCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new ReceivePurchaseOrderCommand(id, request.Quantity, request.ReceiptReference?.Trim() ?? string.Empty), cancellationToken);
            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ModifyInventory)
        .WithTags(Tags.Inventory);
    }

    internal sealed record Request(int Quantity, string? ReceiptReference);
}
