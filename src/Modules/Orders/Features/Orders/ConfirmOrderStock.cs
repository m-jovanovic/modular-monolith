using Microsoft.EntityFrameworkCore;
using Orbit.Common.Domain;
using Orbit.Common.EventBus;
using Orbit.Common.Outbox;
using Orbit.Common;
using Orbit.Modules.Inventory.Contracts;
using Orbit.Modules.Orders.Database;
using Orbit.Modules.Orders.Domain.Orders;

namespace Orbit.Modules.Orders.Features.Orders;

public sealed record ConfirmOrderStockCommand(Guid OrderId);

internal sealed class ConfirmOrderStockCommandHandler(
    TimeProvider timeProvider,
    OrdersDbContext dbContext)
{
    public async Task<Result> Handle(ConfirmOrderStockCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await dbContext.Orders.Include(o => o.Items).SingleOrDefaultAsync(o => o.Id == command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.ConfirmStock(timeProvider.GetUtcNow().UtcDateTime);
        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class OrderStockReservedIntegrationEventHandler(
    ConfirmOrderStockCommandHandler handler)
    : IntegrationEventHandler<OrderStockReservedIntegrationEvent>
{
    public override async Task Handle(
        OrderStockReservedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new ConfirmOrderStockCommand(integrationEvent.OrderId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(ConfirmOrderStockCommand), result.Error);
        }
    }
}
