using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Orders.IntegrationEvents;

namespace Orbit.Modules.Shipments.Application.Shipments.CancelShipmentByOrder;

public sealed class OrderCancelledIntegrationEventHandler(
    ICommandHandler<CancelShipmentByOrderCommand> handler)
    : IntegrationEventHandler<OrderCancelledIntegrationEvent>
{
    public override async Task Handle(
        OrderCancelledIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new CancelShipmentByOrderCommand(integrationEvent.OrderId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(CancelShipmentByOrderCommand), result.Error);
        }
    }
}
