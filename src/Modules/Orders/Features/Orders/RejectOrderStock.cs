using Microsoft.EntityFrameworkCore;
using Orbit.Common.Domain;
using Orbit.Common.EventBus;
using Orbit.Common.Outbox;
using Orbit.Common;
using Orbit.Modules.Inventory.Contracts;
using Orbit.Modules.Orders.Database;
using Orbit.Modules.Orders.Domain.Orders;

namespace Orbit.Modules.Orders.Features.Orders;

internal sealed class OrderStockRejectedIntegrationEventHandler(
    RejectOrderStockCommandHandler handler)
    : IntegrationEventHandler<OrderStockRejectedIntegrationEvent>
{
    public override async Task Handle(
        OrderStockRejectedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new RejectOrderStockCommand(integrationEvent.OrderId, integrationEvent.Reason),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(RejectOrderStockCommand), result.Error);
        }
    }
}

public sealed record RejectOrderStockCommand(Guid OrderId, string Reason);

internal sealed class RejectOrderStockCommandHandler(
    TimeProvider timeProvider,
    OrdersDbContext dbContext)
{
    public async Task<Result> Handle(RejectOrderStockCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await dbContext.Orders.Include(o => o.Items).SingleOrDefaultAsync(o => o.Id == command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.RejectNoStock(command.Reason, timeProvider.GetUtcNow().UtcDateTime);
        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
