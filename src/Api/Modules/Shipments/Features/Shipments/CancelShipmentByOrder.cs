using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Contracts;
using ModularMonolith.Modules.Shipments.Database;
using ModularMonolith.Modules.Shipments.Domain.Shipments;

namespace ModularMonolith.Modules.Shipments.Features.Shipments;

public sealed record CancelShipmentByOrderCommand(Guid OrderId);

internal sealed class CancelShipmentByOrderCommandHandler(
    TimeProvider timeProvider,
    ShipmentsDbContext dbContext)
{
    public async Task<Result> Handle(
        CancelShipmentByOrderCommand command,
        CancellationToken cancellationToken = default)
    {
        await dbContext.LockOrderAsync(command.OrderId, cancellationToken);
        await dbContext.RecordCancellationAsync(command.OrderId, cancellationToken);

        Shipment? shipment = await dbContext.Shipments.Include(s => s.Items).SingleOrDefaultAsync(s => s.OrderId == command.OrderId, cancellationToken);
        if (shipment is null)
        {
            return Result.Success();
        }

        Result result = shipment.CancelBeforeDispatch(timeProvider.GetUtcNow().UtcDateTime);
        if (result.IsFailure)
        {
            // If already dispatched, keep shipment active and preserve warehouse integrity.
            return Result.Success();
        }

        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class OrderCancelledIntegrationEventHandler(
    CancelShipmentByOrderCommandHandler handler)
    : IntegrationEventHandler<OrderCancelledIntegrationEvent>
{
    public override async Task Handle(
        OrderCancelledIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new CancelShipmentByOrderCommand(integrationEvent.OrderId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new AppException(nameof(CancelShipmentByOrderCommand), result.Error);
        }
    }
}
