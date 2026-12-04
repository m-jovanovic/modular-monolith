using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Shipments.IntegrationEvents;

namespace Orbit.Modules.Inventory.Application.Reservations.CommitDispatchedStock;

public sealed class ShipmentDispatchedIntegrationEventHandler(
    ICommandHandler<CommitDispatchedStockCommand> handler)
    : IntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
{
    public override async Task Handle(
        ShipmentDispatchedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new CommitDispatchedStockCommand(integrationEvent.OrderId, integrationEvent.ShipmentNumber),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(CommitDispatchedStockCommand), result.Error);
        }
    }
}
