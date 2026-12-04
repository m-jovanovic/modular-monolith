using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Application.Stock.RestockItem;

internal sealed class RestockItemCommandHandler(
    IStockRepository stockRepository,
    IDateTimeProvider dateTimeProvider,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<RestockItemCommand>
{
    public async Task<Result> Handle(RestockItemCommand command, CancellationToken cancellationToken = default)
    {
        StockItem? item = await stockRepository.GetByProductIdAsync(command.ProductId, cancellationToken);
        if (item is null)
        {
            return Result.Failure(InventoryErrors.StockItemNotFound(command.ProductId));
        }

        Result<StockMovement> result = item.Restock(command.Quantity, command.Reference, dateTimeProvider.UtcNow);
        if (result is not StockMovement restockMovement)
        {
            return result.Error;
        }

        stockRepository.InsertMovement(restockMovement);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
