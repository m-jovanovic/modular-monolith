using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Catalog.Contracts;
using ModularMonolith.Modules.Inventory.Database;
using ModularMonolith.Modules.Inventory.Domain.Stock;

namespace ModularMonolith.Modules.Inventory.Features.Stock;

public sealed record MarkStockDiscontinuedCommand(Guid ProductId);

internal sealed class MarkStockDiscontinuedCommandHandler(
    TimeProvider timeProvider,
    InventoryDb db)
{
    public Task Handle(
        MarkStockDiscontinuedCommand command,
        CancellationToken cancellationToken = default) =>
        db.Session.InTransactionAsync(
            async () =>
            {
                await db.LockProductAsync(command.ProductId, cancellationToken);

                // Recorded even when there is no stock item yet: product-published may be handled after this event.
                await db.RecordDiscontinuationAsync(command.ProductId, cancellationToken);

                StockItem? item = await db.GetStockItemForUpdateAsync(command.ProductId, cancellationToken);
                if (item is not null)
                {
                    item.MarkDiscontinued(timeProvider.GetUtcNow().UtcDateTime);
                    await db.SaveStockAsync([item], [], cancellationToken);
                }
            },
            cancellationToken);
}

internal sealed class ProductDiscontinuedIntegrationEventHandler(
    MarkStockDiscontinuedCommandHandler handler)
    : IntegrationEventHandler<ProductDiscontinuedIntegrationEvent>
{
    public override Task Handle(
        ProductDiscontinuedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default) =>
        handler.Handle(
            new MarkStockDiscontinuedCommand(integrationEvent.ProductId),
            cancellationToken);
}
