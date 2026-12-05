using FluentValidation;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.EntityFrameworkCore;
using Orbit.Common;
using Orbit.Common.Domain;
using Orbit.Common.EventBus;
using Orbit.Common.Outbox;
using Orbit.Common.Web;
using Orbit.Modules.Shipments.Contracts;
using Orbit.Modules.Shipments.Database;
using Orbit.Modules.Shipments.Domain.Shipments;

namespace Orbit.Modules.Shipments.Features.Shipments;

public sealed record DispatchShipmentCommand(
    Guid ShipmentId,
    string Carrier,
    string? TrackingCode);

internal sealed class DispatchShipmentCommandHandler(
    TimeProvider timeProvider,
    IValidator<DispatchShipmentCommand> validator,
    ShipmentsDbContext dbContext)
{
    public async Task<Result> Handle(
        DispatchShipmentCommand command,
        CancellationToken cancellationToken = default)
    {
        if (await validator.ValidateToErrorAsync(command, cancellationToken) is Error validationError)
        {
            return validationError;
        }

        Shipment? shipment = await dbContext.Shipments.Include(s => s.Items).SingleOrDefaultAsync(s => s.Id == command.ShipmentId, cancellationToken);
        if (shipment is null)
        {
            return Result.Failure(ShipmentErrors.NotFound(command.ShipmentId));
        }

        Result result = shipment.Dispatch(command.Carrier, command.TrackingCode, timeProvider.GetUtcNow().UtcDateTime);
        if (result.IsFailure)
        {
            return result;
        }

        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class DispatchShipmentCommandValidator : AbstractValidator<DispatchShipmentCommand>
{
    public DispatchShipmentCommandValidator()
    {
        RuleFor(c => c.ShipmentId).NotEmpty();
        RuleFor(c => c.Carrier).NotEmpty().MaximumLength(80);
        RuleFor(c => c.TrackingCode).MaximumLength(80);
    }
}

internal static class DispatchShipmentEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/shipments/{id:guid}/dispatch", async (
            Guid id,
            Request request,
            DispatchShipmentCommandHandler handler,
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

internal sealed class ShipmentDispatchedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ShipmentDispatchedDomainEvent>
{
    public override async Task Handle(
        ShipmentDispatchedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ShipmentDispatchedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ShipmentId,
                domainEvent.ShipmentNumber,
                domainEvent.OrderId,
                domainEvent.Carrier,
                domainEvent.TrackingCode),
            cancellationToken);
    }
}
