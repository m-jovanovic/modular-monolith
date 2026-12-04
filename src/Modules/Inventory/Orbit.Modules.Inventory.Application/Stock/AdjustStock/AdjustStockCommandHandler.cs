using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Application.Stock.AdjustStock;

internal sealed class AdjustStockCommandHandler(
    IStockRepository stockRepository,
    IDateTimeProvider dateTimeProvider,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<AdjustStockCommand>
{
    public async Task<Result> Handle(AdjustStockCommand command, CancellationToken cancellationToken = default)
    {
        StockItem? item = await stockRepository.GetByProductIdAsync(command.ProductId, cancellationToken);
        if (item is null)
        {
            return Result.Failure(InventoryErrors.StockItemNotFound(command.ProductId));
        }

        Result<StockMovement> result = item.Adjust(
            command.QuantityDelta,
            command.ReorderThreshold,
            command.Reason,
            dateTimeProvider.UtcNow);

        if (result is not StockMovement adjustMovement)
        {
            return result.Error;
        }

        stockRepository.InsertMovement(adjustMovement);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
