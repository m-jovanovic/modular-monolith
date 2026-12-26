using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Inventory.Contracts;
using ModularMonolith.Modules.Orders.Database;

namespace ModularMonolith.Modules.Orders.Features.Orders;

internal sealed class OrderStockReservedIntegrationEventHandler(
    TimeProvider timeProvider,
    OrdersDb db)
    : GroupedIntegrationEventHandler<OrderStockReservedIntegrationEvent>
{
    public override Task LockAsync(IReadOnlyCollection<OrderStockReservedIntegrationEvent> integrationEvents, CancellationToken cancellationToken) =>
        db.LockOrdersAsync([.. integrationEvents.Select(e => e.OrderId)], cancellationToken);

    public override Task Handle(
        OrderStockReservedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default) =>
        db.ApplySagaChangeAsync(
            integrationEvent.OrderId,
            order => order.ConfirmStock(timeProvider.GetUtcNow().UtcDateTime),
            cancellationToken);
}
