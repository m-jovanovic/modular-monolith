using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.IntegrationEvents;

namespace Orbit.Modules.Orders.Application.Orders.RejectOrderStock;

public sealed class OrderStockRejectedIntegrationEventHandler(
    ICommandHandler<RejectOrderStockCommand> handler)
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
