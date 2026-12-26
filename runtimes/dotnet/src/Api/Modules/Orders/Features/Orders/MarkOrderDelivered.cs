using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Shipments.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Orders;

internal sealed class ShipmentDeliveredIntegrationEventHandler(
    TimeProvider timeProvider,
    OrdersDb db)
    : IntegrationEventHandler<ShipmentDeliveredIntegrationEvent>
{
    public override Task Handle(
        ShipmentDeliveredIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default) =>
        db.ApplySagaChangeAsync(
            integrationEvent.OrderId,
            order => order.MarkDelivered(timeProvider.GetUtcNow().UtcDateTime),
            cancellationToken);
}
