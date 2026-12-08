using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Modules.Inventory.Database;
using ModularMonolith.Modules.Inventory.Domain.Reservations;
using ModularMonolith.Modules.Inventory.Domain.Stock;
using ModularMonolith.Modules.Shipments.Contracts;

namespace ModularMonolith.Modules.Inventory.Features.Reservations;

public sealed record CommitDispatchedStockCommand(Guid OrderId, string ShipmentNumber);

internal sealed class CommitDispatchedStockCommandHandler(
    TimeProvider timeProvider,
    InventoryDbContext dbContext)
{
    public async Task<Result> Handle(
        CommitDispatchedStockCommand command,
        CancellationToken cancellationToken = default)
    {
        // Same per-order lock as reserve and release, so a cancellation and a dispatch never interleave.
        await dbContext.LockOrderAsync(command.OrderId, cancellationToken);

        StockReservation? reservation =
            await dbContext.StockReservations.Include(r => r.Lines).SingleOrDefaultAsync(r => r.OrderId == command.OrderId, cancellationToken);

        if (reservation is null || reservation.Status is not (ReservationStatus.Reserved or ReservationStatus.Released))
        {
            return Result.Success();
        }

        bool wasReleased = reservation.Status == ReservationStatus.Released;
        DateTime utcNow = timeProvider.GetUtcNow().UtcDateTime;
        Guid[] productIds = reservation.Lines.Select(l => l.ProductId).Distinct().OrderBy(id => id).ToArray();
        IReadOnlyDictionary<Guid, StockItem> lockedItems =
            await dbContext.GetStockItemsForUpdateAsync(productIds, cancellationToken);

        reservation.MarkCommitted(utcNow);

        foreach (StockReservationLine line in reservation.Lines)
        {
            if (lockedItems.TryGetValue(line.ProductId, out StockItem? stockItem))
            {
                StockMovement movement = wasReleased
                    ? stockItem.DispatchReleased(line.Quantity, command.ShipmentNumber, utcNow)
                    : stockItem.CommitDispatch(line.Quantity, command.ShipmentNumber, utcNow);
                dbContext.StockMovements.Add(movement);
            }
        }

        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

internal sealed class ShipmentDispatchedIntegrationEventHandler(
    CommitDispatchedStockCommandHandler handler)
    : IntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
{
    public override async Task Handle(
        ShipmentDispatchedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new CommitDispatchedStockCommand(integrationEvent.OrderId, integrationEvent.ShipmentNumber),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new AppException(nameof(CommitDispatchedStockCommand), result.Error);
        }
    }
}
