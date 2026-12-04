using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Orders.IntegrationEvents;

namespace Orbit.Modules.Inventory.Application.Reservations.ReleaseOrderStock;

public sealed class OrderCancelledIntegrationEventHandler(
    ICommandHandler<ReleaseOrderStockCommand> handler)
    : IntegrationEventHandler<OrderCancelledIntegrationEvent>
{
    public override async Task Handle(
        OrderCancelledIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new ReleaseOrderStockCommand(integrationEvent.OrderId, integrationEvent.OrderNumber),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(ReleaseOrderStockCommand), result.Error);
        }
    }
}
