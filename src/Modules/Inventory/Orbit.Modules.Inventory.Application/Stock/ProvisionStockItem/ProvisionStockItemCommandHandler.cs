using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Application.Stock.ProvisionStockItem;

internal sealed class ProvisionStockItemCommandHandler(
    IStockRepository stockRepository,
    IDateTimeProvider dateTimeProvider,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<ProvisionStockItemCommand>
{
    public async Task<Result> Handle(
        ProvisionStockItemCommand command,
        CancellationToken cancellationToken = default)
    {
        StockItem? existing = await stockRepository.GetByProductIdAsync(command.ProductId, cancellationToken);
        if (existing is not null)
        {
            return Result.Success();
        }

        (StockItem item, StockMovement? initialMovement) = StockItem.Provision(
            command.ProductId,
            command.Sku,
            command.ProductName,
            command.InitialQuantity,
            command.ReorderThreshold,
            dateTimeProvider.UtcNow);

        stockRepository.InsertStockItem(item);
        if (initialMovement is not null)
        {
            stockRepository.InsertMovement(initialMovement);
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
