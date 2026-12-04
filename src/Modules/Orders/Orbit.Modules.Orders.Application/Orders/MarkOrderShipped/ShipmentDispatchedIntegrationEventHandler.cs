using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Shipments.IntegrationEvents;

namespace Orbit.Modules.Orders.Application.Orders.MarkOrderShipped;

public sealed class ShipmentDispatchedIntegrationEventHandler(
    ICommandHandler<MarkOrderShippedCommand> handler)
    : IntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
{
    public override async Task Handle(
        ShipmentDispatchedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new MarkOrderShippedCommand(
                integrationEvent.OrderId,
                integrationEvent.Carrier,
                integrationEvent.TrackingCode),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(MarkOrderShippedCommand), result.Error);
        }
    }
}
