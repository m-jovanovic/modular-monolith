using Microsoft.EntityFrameworkCore;
using Orbit.Common.Domain;
using Orbit.Common.EventBus;
using Orbit.Common.Outbox;
using Orbit.Common;
using Orbit.Modules.Inventory.Database;
using Orbit.Modules.Inventory.Domain.Reservations;
using Orbit.Modules.Inventory.Domain.Stock;
using Orbit.Modules.Shipments.Contracts;

namespace Orbit.Modules.Inventory.Features.Reservations;

public sealed record CommitDispatchedStockCommand(Guid OrderId, string ShipmentNumber);

internal sealed class CommitDispatchedStockCommandHandler(
    TimeProvider timeProvider,
    InventoryDbContext dbContext)
{
    public async Task<Result> Handle(
        CommitDispatchedStockCommand command,
        CancellationToken cancellationToken = default)
    {
        StockReservation? reservation =
            await dbContext.StockReservations.Include(r => r.Lines).SingleOrDefaultAsync(r => r.OrderId == command.OrderId, cancellationToken);

        if (reservation is null || reservation.Status != ReservationStatus.Reserved)
        {
            return Result.Success();
        }

        DateTime utcNow = timeProvider.GetUtcNow().UtcDateTime;
        Guid[] productIds = reservation.Lines.Select(l => l.ProductId).Distinct().OrderBy(id => id).ToArray();
        IReadOnlyDictionary<Guid, StockItem> lockedItems =
            await dbContext.GetStockItemsForUpdateAsync(productIds, cancellationToken);

        if (!reservation.MarkCommitted(utcNow))
        {
            return Result.Success();
        }

        foreach (StockReservationLine line in reservation.Lines)
        {
            if (lockedItems.TryGetValue(line.ProductId, out StockItem? stockItem))
            {
                StockMovement movement = stockItem.CommitDispatch(line.Quantity, command.ShipmentNumber, utcNow);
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
            throw new OrbitException(nameof(CommitDispatchedStockCommand), result.Error);
        }
    }
}
