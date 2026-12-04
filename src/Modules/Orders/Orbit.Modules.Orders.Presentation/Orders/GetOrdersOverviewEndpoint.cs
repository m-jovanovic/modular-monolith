using System.Security.Claims;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Orders.Application.Orders.GetOrdersOverview;

namespace Orbit.Modules.Orders.Presentation.Orders;

internal sealed class GetOrdersOverviewEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/orders/overview", async (
            ClaimsPrincipal claims,
            IQueryHandler<GetOrdersOverviewQuery, OrdersOverviewResponse> handler,
            CancellationToken cancellationToken) =>
        {
            if (!claims.TryGetCustomerScope(Permissions.ManageOrders, out Guid? customerId))
            {
                return Results.Unauthorized();
            }

            Result<OrdersOverviewResponse> result =
                await handler.Handle(new GetOrdersOverviewQuery(customerId), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadOrders)
        .WithTags(Tags.Orders);
    }
}
