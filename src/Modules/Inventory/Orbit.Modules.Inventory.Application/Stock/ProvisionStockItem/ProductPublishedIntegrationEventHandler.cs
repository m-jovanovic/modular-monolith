using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Catalog.IntegrationEvents;

namespace Orbit.Modules.Inventory.Application.Stock.ProvisionStockItem;

public sealed class ProductPublishedIntegrationEventHandler(
    ICommandHandler<ProvisionStockItemCommand> handler)
    : IntegrationEventHandler<ProductPublishedIntegrationEvent>
{
    public override async Task Handle(
        ProductPublishedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new ProvisionStockItemCommand(
                integrationEvent.ProductId,
                integrationEvent.Sku,
                integrationEvent.Name,
                integrationEvent.InitialStockQuantity,
                integrationEvent.ReorderThreshold),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(ProvisionStockItemCommand), result.Error);
        }
    }
}
