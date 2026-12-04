using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.Reservations;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Application.Reservations.ReleaseOrderStock;

internal sealed class ReleaseOrderStockCommandHandler(
    IStockRepository stockRepository,
    IDateTimeProvider dateTimeProvider,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<ReleaseOrderStockCommand>
{
    public async Task<Result> Handle(
        ReleaseOrderStockCommand command,
        CancellationToken cancellationToken = default)
    {
        await stockRepository.LockOrderAsync(command.OrderId, cancellationToken);
        await stockRepository.RecordCancellationAsync(command.OrderId, cancellationToken);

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

        if (!reservation.MarkReleased(utcNow))
        {
            return Result.Success();
        }

        foreach (StockReservationLine line in reservation.Lines)
        {
            if (lockedItems.TryGetValue(line.ProductId, out StockItem? stockItem))
            {
                StockMovement movement = stockItem.ReleaseReservation(line.Quantity, command.OrderNumber, utcNow);
                stockRepository.InsertMovement(movement);
            }
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
