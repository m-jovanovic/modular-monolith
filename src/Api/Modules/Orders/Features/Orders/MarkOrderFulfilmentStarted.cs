using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Orders.Domain.Orders;
using ModularMonolith.Modules.Shipments.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Orders;

public sealed record MarkOrderFulfilmentStartedCommand(Guid OrderId);

internal sealed class MarkOrderFulfilmentStartedCommandHandler(
    TimeProvider timeProvider,
    OrdersDbContext dbContext)
{
    public async Task<Result> Handle(MarkOrderFulfilmentStartedCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await dbContext.Orders.SingleOrDefaultAsync(o => o.Id == command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.MarkFulfilmentStarted(timeProvider.GetUtcNow().UtcDateTime);
        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class ShipmentFulfilmentStartedIntegrationEventHandler(
    MarkOrderFulfilmentStartedCommandHandler handler)
    : IntegrationEventHandler<ShipmentFulfilmentStartedIntegrationEvent>
{
    public override Task Handle(
        ShipmentFulfilmentStartedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default) =>
        handler.Handle(new MarkOrderFulfilmentStartedCommand(integrationEvent.OrderId), cancellationToken);
}
