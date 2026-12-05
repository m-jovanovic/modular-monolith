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

public sealed record ConfirmShipmentDeliveryCommand(Guid ShipmentId);

internal sealed class ConfirmShipmentDeliveryCommandHandler(
    TimeProvider timeProvider,
    IValidator<ConfirmShipmentDeliveryCommand> validator,
    ShipmentsDbContext dbContext)
{
    public async Task<Result> Handle(
        ConfirmShipmentDeliveryCommand command,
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

        Result result = shipment.ConfirmDelivery(timeProvider.GetUtcNow().UtcDateTime);
        if (result.IsFailure)
        {
            return result;
        }

        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class ConfirmShipmentDeliveryCommandValidator : AbstractValidator<ConfirmShipmentDeliveryCommand>
{
    public ConfirmShipmentDeliveryCommandValidator() => RuleFor(c => c.ShipmentId).NotEmpty();
}

internal static class ConfirmShipmentDeliveryEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/shipments/{id:guid}/deliver", async (
            Guid id,
            ConfirmShipmentDeliveryCommandHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(new ConfirmShipmentDeliveryCommand(id), cancellationToken);
            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ManageShipments)
        .WithTags(Tags.Shipments);
    }
}

internal sealed class ShipmentDeliveredDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ShipmentDeliveredDomainEvent>
{
    public override async Task Handle(
        ShipmentDeliveredDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ShipmentDeliveredIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ShipmentId,
                domainEvent.ShipmentNumber,
                domainEvent.OrderId,
                domainEvent.DeliveredAtUtc),
            cancellationToken);
    }
}
