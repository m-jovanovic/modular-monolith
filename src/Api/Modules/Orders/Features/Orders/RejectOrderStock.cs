using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Inventory.Contracts;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Orders.Domain.Orders;

namespace ModularMonolith.Modules.Orders.Features.Orders;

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
            throw new AppException(nameof(RejectOrderStockCommand), result.Error);
        }
    }
}
