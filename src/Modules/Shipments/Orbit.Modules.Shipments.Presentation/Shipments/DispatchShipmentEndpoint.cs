using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Shipments.Application.Shipments.DispatchShipment;

namespace Orbit.Modules.Shipments.Presentation.Shipments;

internal sealed class DispatchShipmentEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/shipments/{id:guid}/dispatch", async (
            Guid id,
            Request request,
            ICommandHandler<DispatchShipmentCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(
                new DispatchShipmentCommand(id, request.Carrier, request.TrackingCode),
                cancellationToken);

            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ManageShipments)
        .WithTags(Tags.Shipments);
    }

    internal sealed record Request(string Carrier, string? TrackingCode);
}
