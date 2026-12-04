using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Shipments.IntegrationEvents;

namespace Orbit.Modules.Orders.Application.Orders.MarkOrderDelivered;

public sealed class ShipmentDeliveredIntegrationEventHandler(
    ICommandHandler<MarkOrderDeliveredCommand> handler)
    : IntegrationEventHandler<ShipmentDeliveredIntegrationEvent>
{
    public override async Task Handle(
        ShipmentDeliveredIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new MarkOrderDeliveredCommand(integrationEvent.OrderId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(MarkOrderDeliveredCommand), result.Error);
        }
    }
}
