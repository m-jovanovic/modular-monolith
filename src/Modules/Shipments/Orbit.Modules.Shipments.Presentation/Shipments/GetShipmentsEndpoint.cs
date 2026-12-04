using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Shipments.Application.Shipments.GetShipments;

namespace Orbit.Modules.Shipments.Presentation.Shipments;

internal sealed class GetShipmentsEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/shipments", async (
            string? status,
            IQueryHandler<GetShipmentsQuery, IReadOnlyCollection<ShipmentResponse>> handler,
            CancellationToken cancellationToken) =>
        {
            Result<IReadOnlyCollection<ShipmentResponse>> result =
                await handler.Handle(new GetShipmentsQuery(status), cancellationToken);

            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadShipments)
        .WithTags(Tags.Shipments);
    }
}
