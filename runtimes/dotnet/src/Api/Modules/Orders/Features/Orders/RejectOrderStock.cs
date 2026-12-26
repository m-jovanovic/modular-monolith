using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Inventory.Contracts;
using ModularMonolith.Modules.Orders.Database;

namespace ModularMonolith.Modules.Orders.Features.Orders;

internal sealed class OrderStockRejectedIntegrationEventHandler(
    TimeProvider timeProvider,
    OrdersDb db)
    : IntegrationEventHandler<OrderStockRejectedIntegrationEvent>
{
    public override Task Handle(
        OrderStockRejectedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default) =>
        db.ApplySagaChangeAsync(
            integrationEvent.OrderId,
            order => order.RejectNoStock(integrationEvent.Reason, timeProvider.GetUtcNow().UtcDateTime),
            cancellationToken);
}
