using System.Security.Claims;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Orders.Application.Orders.PlaceOrder;

namespace Orbit.Modules.Orders.Presentation.Orders;

internal sealed class PlaceOrderEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/orders", async (
            ClaimsPrincipal claims,
            Request request,
            ICommandHandler<PlaceOrderCommand, Guid> handler,
            CancellationToken cancellationToken) =>
        {
            string? sub = claims.FindFirstValue("orbit_uid")
                ?? claims.FindFirstValue("sub")
                ?? claims.FindFirstValue(ClaimTypes.NameIdentifier);
            if (!Guid.TryParse(sub, out Guid customerId))
            {
                return Results.Unauthorized();
            }

            string? email = claims.FindFirstValue("email") ?? claims.FindFirstValue(ClaimTypes.Email);

            PlaceOrderLineRequest[] lines = request.Items
                .Select(i => new PlaceOrderLineRequest(i.ProductId, i.Quantity))
                .ToArray();

            Result<Guid> result = await handler.Handle(
                new PlaceOrderCommand(
                    customerId,
                    email,
                    request.RecipientName,
                    request.ShippingStreet,
                    request.ShippingCity,
                    request.ShippingCountry,
                    request.ShippingPostalCode,
                    lines),
                cancellationToken);

            return result.Match(
                orderId => Results.Created($"/api/orders/{orderId}", new { orderId }),
                ApiResults.Problem);
        })
        .RequirePermission(Permissions.CreateOrders)
        .WithTags(Tags.Orders);
    }

    internal sealed record OrderLineItemInput(Guid ProductId, int Quantity);

    internal sealed record Request(
        string? RecipientName,
        string ShippingStreet,
        string ShippingCity,
        string ShippingCountry,
        string ShippingPostalCode,
        IReadOnlyCollection<OrderLineItemInput> Items);
}
