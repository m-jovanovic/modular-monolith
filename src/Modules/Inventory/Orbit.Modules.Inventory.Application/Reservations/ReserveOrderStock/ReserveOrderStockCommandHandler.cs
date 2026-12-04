using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Inventory.Domain.Abstractions;
using Orbit.Modules.Inventory.Domain.Reservations;
using Orbit.Modules.Inventory.Domain.Stock;

namespace Orbit.Modules.Inventory.Application.Reservations.ReserveOrderStock;

internal sealed class ReserveOrderStockCommandHandler(
    IStockRepository stockRepository,
    IDateTimeProvider dateTimeProvider,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<ReserveOrderStockCommand>
{
    public async Task<Result> Handle(
        ReserveOrderStockCommand command,
        CancellationToken cancellationToken = default)
    {
        await stockRepository.LockOrderAsync(command.OrderId, cancellationToken);
        if (await stockRepository.WasOrderCancelledAsync(command.OrderId, cancellationToken))
        {
            return Result.Success();
        }

        StockReservation? existing = await stockRepository.GetReservationByOrderIdAsync(command.OrderId, cancellationToken);
        if (existing is not null)
        {
            return Result.Success();
        }

        DateTime utcNow = dateTimeProvider.UtcNow;
        Guid[] distinctProductIds = command.Lines
            .Select(l => l.ProductId)
            .Distinct()
            .OrderBy(id => id)
            .ToArray();

        IReadOnlyDictionary<Guid, StockItem> lockedItems =
            await stockRepository.GetByProductIdsForUpdateAsync(distinctProductIds, cancellationToken);

        // First verify availability across all lines before mutating
        List<string> shortages = [];
        foreach (ReserveOrderStockLine line in command.Lines)
        {
            if (!lockedItems.TryGetValue(line.ProductId, out StockItem? stockItem))
            {
                shortages.Add($"SKU '{line.Sku}' has not been provisioned in warehouse inventory.");
                continue;
            }

            if (stockItem.AvailableQuantity < line.Quantity)
            {
                shortages.Add(
                    $"SKU '{line.Sku}' requested {line.Quantity} but only {stockItem.AvailableQuantity} available.");
            }
        }

        if (shortages.Count > 0)
        {
            StockReservation rejected = StockReservation.CreateRejected(
                command.OrderId,
                command.OrderNumber,
                command.RecipientName,
                string.Join(" ", shortages),
                utcNow);

            stockRepository.InsertReservation(rejected);
            await unitOfWork.SaveChangesAsync(cancellationToken);
            return Result.Success();
        }

        List<ReservedLineSnapshot> reservedSnapshots = [];
        foreach (ReserveOrderStockLine line in command.Lines)
        {
            StockItem stockItem = lockedItems[line.ProductId];
            Result<StockMovement> reserveResult = stockItem.Reserve(line.Quantity, command.OrderNumber, utcNow);
            if (reserveResult is not StockMovement reserveMovement)
            {
                return reserveResult.Error;
            }

            stockRepository.InsertMovement(reserveMovement);
            reservedSnapshots.Add(new ReservedLineSnapshot(
                line.ProductId,
                stockItem.Sku,
                stockItem.ProductName,
                line.Quantity));
        }

        StockReservation reservation = StockReservation.CreateReserved(
            command.OrderId,
            command.OrderNumber,
            command.RecipientName,
            command.ShippingStreet,
            command.ShippingCity,
            command.ShippingCountry,
            command.ShippingPostalCode,
            reservedSnapshots,
            utcNow,
            command.CustomerId);

        stockRepository.InsertReservation(reservation);
        await unitOfWork.SaveChangesAsync(cancellationToken);

        return Result.Success();
    }
}
