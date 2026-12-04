using System.Security.Claims;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Application.Paging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Orders.Application.Orders.GetOrderById;
using Orbit.Modules.Orders.Application.Orders.GetOrders;

namespace Orbit.Modules.Orders.Presentation.Orders;

internal sealed class GetOrdersEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/orders", async (
            ClaimsPrincipal claims,
            bool? mineOnly,
            string? status,
            int? page,
            int? pageSize,
            IQueryHandler<GetOrdersQuery, PagedList<OrderResponse>> handler,
            CancellationToken cancellationToken) =>
        {
            if (!claims.TryGetCustomerScope(Permissions.ManageOrders, out Guid? filterCustomerId, mineOnly == true))
            {
                return Results.Unauthorized();
            }

            Result<PagedList<OrderResponse>> result = await handler.Handle(
                new GetOrdersQuery(filterCustomerId, status, page ?? 1, pageSize ?? 25),
                cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadOrders)
        .WithTags(Tags.Orders);
    }
}
