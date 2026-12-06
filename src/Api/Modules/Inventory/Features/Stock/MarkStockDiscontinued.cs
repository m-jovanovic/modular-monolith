using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Catalog.Contracts;
using ModularMonolith.Modules.Inventory.Database;
using ModularMonolith.Modules.Inventory.Domain.Stock;

namespace ModularMonolith.Modules.Inventory.Features.Stock;

public sealed record MarkStockDiscontinuedCommand(Guid ProductId);

internal sealed class MarkStockDiscontinuedCommandHandler(
    TimeProvider timeProvider,
    InventoryDbContext dbContext)
{
    public async Task<Result> Handle(
        MarkStockDiscontinuedCommand command,
        CancellationToken cancellationToken = default)
    {
        StockItem? item = await dbContext.StockItems.SingleOrDefaultAsync(s => s.ProductId == command.ProductId, cancellationToken);
        if (item is null)
        {
            return Result.Success();
        }

        item.MarkDiscontinued(timeProvider.GetUtcNow().UtcDateTime);
        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class ProductDiscontinuedIntegrationEventHandler(
    MarkStockDiscontinuedCommandHandler handler)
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
            throw new AppException(nameof(MarkStockDiscontinuedCommand), result.Error);
        }
    }
}
