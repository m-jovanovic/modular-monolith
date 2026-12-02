using System.Reflection;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Common.Presentation.Endpoints;
using Orbit.Common.Presentation.Results;
using Orbit.Modules.Shipments.Application;

namespace Orbit.Modules.Shipments.Presentation;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}

internal static class Tags
{
    internal const string Shipments = "Shipments";
}

internal static class Permissions
{
    internal const string ReadShipments = "shipments:read";
    internal const string ManageShipments = "shipments:manage";
}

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

internal sealed class GetShipmentByIdEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapGet("api/shipments/{id:guid}", async (
            Guid id,
            IQueryHandler<GetShipmentByIdQuery, ShipmentResponse> handler,
            CancellationToken cancellationToken) =>
        {
            Result<ShipmentResponse> result = await handler.Handle(new GetShipmentByIdQuery(id), cancellationToken);
            return result.Match(Results.Ok, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ReadShipments)
        .WithTags(Tags.Shipments);
    }
}

internal sealed class StartShipmentPickingEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/shipments/{id:guid}/start-picking", async (
            Guid id,
            ICommandHandler<StartShipmentPickingCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(new StartShipmentPickingCommand(id), cancellationToken);
            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ManageShipments)
        .WithTags(Tags.Shipments);
    }
}

internal sealed class MarkShipmentPackedEndpoint : IEndpoint
{
    public void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/shipments/{id:guid}/pack", async (
            Guid id,
            ICommandHandler<MarkShipmentPackedCommand> handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(new MarkShipmentPackedCommand(id), cancellationToken);
            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ManageShipments)
        .WithTags(Tags.Shipments);
    }
}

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
