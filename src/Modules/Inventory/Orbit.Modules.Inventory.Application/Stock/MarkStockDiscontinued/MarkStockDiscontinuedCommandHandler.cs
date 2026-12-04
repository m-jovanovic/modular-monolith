using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Application.Stock.MarkStockDiscontinued;

internal sealed class MarkStockDiscontinuedCommandHandler(
    IStockRepository stockRepository,
    IDateTimeProvider dateTimeProvider,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<MarkStockDiscontinuedCommand>
{
    public async Task<Result> Handle(
        MarkStockDiscontinuedCommand command,
        CancellationToken cancellationToken = default)
    {
        StockItem? item = await stockRepository.GetByProductIdAsync(command.ProductId, cancellationToken);
        if (item is null)
        {
            return Result.Success();
        }

        item.MarkDiscontinued(dateTimeProvider.UtcNow);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
