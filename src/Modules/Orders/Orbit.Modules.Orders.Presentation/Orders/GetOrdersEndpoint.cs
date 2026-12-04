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
            Guid? filterCustomerId = null;
            bool canManageAll = claims.FindAll("permission")
                .Any(c => string.Equals(c.Value, Permissions.ManageOrders, StringComparison.Ordinal));

            if (mineOnly == true || !canManageAll)
            {
                string? sub = claims.FindFirstValue("orbit_uid")
                ?? claims.FindFirstValue("sub")
                ?? claims.FindFirstValue(ClaimTypes.NameIdentifier);
                if (!Guid.TryParse(sub, out Guid parsedId))
                {
                    return Results.Unauthorized();
                }

                filterCustomerId = parsedId;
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
