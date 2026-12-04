using System.Security.Claims;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Shipments.Application.Shipments.GetShipmentById;
using Orbit.Modules.Shipments.Application.Shipments.GetShipments;

namespace Orbit.Modules.Shipments.Presentation.Shipments;

internal sealed class GetShipmentByIdEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/shipments/{id:guid}", async (
            ClaimsPrincipal claims,
            Guid id,
            IQueryHandler<GetShipmentByIdQuery, ShipmentResponse> handler,
            CancellationToken cancellationToken) =>
        {
            if (!claims.TryGetCustomerScope(Permissions.ManageShipments, out Guid? customerId))
            {
                return Results.Unauthorized();
            }

            Result<ShipmentResponse> result = await handler.Handle(new GetShipmentByIdQuery(id, customerId), cancellationToken);
            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadShipments)
        .WithTags(Tags.Shipments);
    }
}
