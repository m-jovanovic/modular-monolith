using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Shipments.Application.Shipments.ConfirmShipmentDelivery;

namespace Orbit.Modules.Shipments.Presentation.Shipments;

internal sealed class ConfirmShipmentDeliveryEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/shipments/{id:guid}/deliver", async (
            Guid id,
            ICommandHandler<ConfirmShipmentDeliveryCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(new ConfirmShipmentDeliveryCommand(id), cancellationToken);
            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ManageShipments)
        .WithTags(Tags.Shipments);
    }
}
