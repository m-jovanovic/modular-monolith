using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Orders.Database;
using ModularMonolith.Modules.Shipments.Contracts;

namespace ModularMonolith.Modules.Orders.Features.Orders;

internal sealed class ShipmentFulfilmentStartedIntegrationEventHandler(
    TimeProvider timeProvider,
    OrdersDb db)
    : IntegrationEventHandler<ShipmentFulfilmentStartedIntegrationEvent>
{
    public override Task Handle(
        ShipmentFulfilmentStartedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default) =>
        db.ApplySagaChangeAsync(
            integrationEvent.OrderId,
            order => order.MarkFulfilmentStarted(timeProvider.GetUtcNow().UtcDateTime),
            cancellationToken);
}
