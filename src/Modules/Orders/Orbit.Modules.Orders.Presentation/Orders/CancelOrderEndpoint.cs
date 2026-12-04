using System.Security.Claims;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Orders.Application.Orders.CancelOrder;

namespace Orbit.Modules.Orders.Presentation.Orders;

internal sealed class CancelOrderEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/orders/{id:guid}/cancel", async (
            ClaimsPrincipal claims,
            Guid id,
            Request? request,
            ICommandHandler<CancelOrderCommand> handler,
            CancellationToken cancellationToken) =>
        {
            if (!claims.TryGetCustomerScope(Permissions.ManageOrders, out Guid? customerId))
            {
                return Results.Unauthorized();
            }

            Result result = await handler.Handle(
                new CancelOrderCommand(id, request?.Reason ?? "Cancelled via API", customerId),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.CreateOrders)
        .WithTags(Tags.Orders);
    }

    internal sealed record Request(string? Reason);
}
