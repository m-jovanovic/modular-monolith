using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.Reservations;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Application.Reservations.CommitDispatchedStock;

internal sealed class CommitDispatchedStockCommandHandler(
    IStockRepository stockRepository,
    IDateTimeProvider dateTimeProvider,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<CommitDispatchedStockCommand>
{
    public async Task<Result> Handle(
        CommitDispatchedStockCommand command,
        CancellationToken cancellationToken = default)
    {
        StockReservation? reservation =
            await stockRepository.GetReservationByOrderIdAsync(command.OrderId, cancellationToken);

        if (reservation is null || reservation.Status != ReservationStatus.Reserved)
        {
            return Result.Success();
        }

        DateTime utcNow = dateTimeProvider.UtcNow;
        Guid[] productIds = reservation.Lines.Select(l => l.ProductId).Distinct().OrderBy(id => id).ToArray();
        IReadOnlyDictionary<Guid, StockItem> lockedItems =
            await stockRepository.GetByProductIdsForUpdateAsync(productIds, cancellationToken);

        if (!reservation.MarkCommitted(utcNow))
        {
            return Result.Success();
        }

        foreach (StockReservationLine line in reservation.Lines)
        {
            if (lockedItems.TryGetValue(line.ProductId, out StockItem? stockItem))
            {
                StockMovement movement = stockItem.CommitDispatch(line.Quantity, command.ShipmentNumber, utcNow);
                stockRepository.InsertMovement(movement);
            }
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
