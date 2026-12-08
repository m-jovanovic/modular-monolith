using FluentValidation;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Modules.Shipments.Contracts;
using ModularMonolith.Common.Web;
using ModularMonolith.Modules.Shipments.Database;
using ModularMonolith.Modules.Shipments.Domain.Shipments;

namespace ModularMonolith.Modules.Shipments.Features.Shipments;

public sealed record StartShipmentPickingCommand(Guid ShipmentId);

internal sealed class StartShipmentPickingCommandHandler(
    TimeProvider timeProvider,
    IValidator<StartShipmentPickingCommand> validator,
    ShipmentsDbContext dbContext)
{
    public async Task<Result> Handle(
        StartShipmentPickingCommand command,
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

        Result result = shipment.StartPicking(timeProvider.GetUtcNow().UtcDateTime);
        if (result.IsFailure)
        {
            return result;
        }

        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class StartShipmentPickingCommandValidator : AbstractValidator<StartShipmentPickingCommand>
{
    public StartShipmentPickingCommandValidator() => RuleFor(c => c.ShipmentId).NotEmpty();
}

internal static class StartShipmentPickingEndpoint
{
    public static void MapEndpoint(IEndpointRouteBuilder app)
    {
        app.MapPost("api/shipments/{id:guid}/start-picking", async (
            Guid id,
            StartShipmentPickingCommandHandler handler,
            CancellationToken cancellationToken) =>
        {
            Result result = await handler.Handle(new StartShipmentPickingCommand(id), cancellationToken);
            return result.Match(Results.NoContent, ApiResults.Problem);
        })
        .RequirePermission(Permissions.ManageShipments)
        .WithTags(Tags.Shipments);
    }
}

internal sealed class ShipmentFulfilmentStartedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ShipmentFulfilmentStartedDomainEvent>
{
    public override async Task Handle(
        ShipmentFulfilmentStartedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ShipmentFulfilmentStartedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ShipmentId,
                domainEvent.ShipmentNumber,
                domainEvent.OrderId),
            cancellationToken);
    }
}
