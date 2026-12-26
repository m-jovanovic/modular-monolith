using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Shipments.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Orders;

internal sealed class ShipmentDispatchedIntegrationEventHandler(
    TimeProvider timeProvider,
    OrdersDb db)
    : IntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
{
    public override Task Handle(
        ShipmentDispatchedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default) =>
        db.ApplySagaChangeAsync(
            integrationEvent.OrderId,
            order => order.MarkShipped(integrationEvent.Carrier, integrationEvent.TrackingCode, timeProvider.GetUtcNow().UtcDateTime),
            cancellationToken);
}
