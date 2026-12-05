using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Orders.Domain.Orders;
using ModularMonolith.Modules.Shipments.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Orders;

public sealed record MarkOrderShippedCommand(Guid OrderId, string Carrier, string TrackingCode);

internal sealed class MarkOrderShippedCommandHandler(
    TimeProvider timeProvider,
    OrdersDbContext dbContext)
{
    public async Task<Result> Handle(MarkOrderShippedCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await dbContext.Orders.Include(o => o.Items).SingleOrDefaultAsync(o => o.Id == command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.MarkShipped(command.Carrier, command.TrackingCode, timeProvider.GetUtcNow().UtcDateTime);
        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class ShipmentDispatchedIntegrationEventHandler(
    MarkOrderShippedCommandHandler handler)
    : IntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
{
    public override async Task Handle(
        ShipmentDispatchedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new MarkOrderShippedCommand(
                integrationEvent.OrderId,
                integrationEvent.Carrier,
                integrationEvent.TrackingCode),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new AppException(nameof(MarkOrderShippedCommand), result.Error);
        }
    }
}
