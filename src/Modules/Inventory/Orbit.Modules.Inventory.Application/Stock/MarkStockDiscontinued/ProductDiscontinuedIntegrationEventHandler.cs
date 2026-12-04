using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Catalog.IntegrationEvents;

namespace Orbit.Modules.Inventory.Application.Stock.MarkStockDiscontinued;

public sealed class ProductDiscontinuedIntegrationEventHandler(
    ICommandHandler<MarkStockDiscontinuedCommand> handler)
    : IntegrationEventHandler<ProductDiscontinuedIntegrationEvent>
{
    public override async Task Handle(
        ProductDiscontinuedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new MarkStockDiscontinuedCommand(integrationEvent.ProductId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(MarkStockDiscontinuedCommand), result.Error);
        }
    }
}
