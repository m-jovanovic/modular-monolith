using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.IntegrationEvents;

namespace Orbit.Modules.Orders.Application.Orders.ConfirmOrderStock;

public sealed class OrderStockReservedIntegrationEventHandler(
    ICommandHandler<ConfirmOrderStockCommand> handler)
    : IntegrationEventHandler<OrderStockReservedIntegrationEvent>
{
    public override async Task Handle(
        OrderStockReservedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new ConfirmOrderStockCommand(integrationEvent.OrderId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(ConfirmOrderStockCommand), result.Error);
        }
    }
}
