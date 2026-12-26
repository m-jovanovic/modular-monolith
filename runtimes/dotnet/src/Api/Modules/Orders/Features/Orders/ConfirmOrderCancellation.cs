using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Shipments.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Orders;

internal sealed class OrderCancellationAcceptedIntegrationEventHandler(
    TimeProvider timeProvider,
    OrdersDb db)
    : IntegrationEventHandler<OrderCancellationAcceptedIntegrationEvent>
{
    public override Task Handle(
        OrderCancellationAcceptedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default) =>
        db.ApplySagaChangeAsync(
            integrationEvent.OrderId,
            order => order.ConfirmCancellation(timeProvider.GetUtcNow().UtcDateTime),
            cancellationToken);
}
