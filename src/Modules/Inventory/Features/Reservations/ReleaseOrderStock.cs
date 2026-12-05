using Microsoft.EntityFrameworkCore;
using Orbit.Common.Domain;
using Orbit.Common.EventBus;
using Orbit.Common.Outbox;
using Orbit.Common;
using Orbit.Modules.Inventory.Database;
using Orbit.Modules.Inventory.Domain.Reservations;
using Orbit.Modules.Inventory.Domain.Stock;
using Orbit.Modules.Orders.Contracts;

namespace Orbit.Modules.Inventory.Features.Reservations;

internal sealed class OrderCancelledIntegrationEventHandler(
    ReleaseOrderStockCommandHandler handler)
    : IntegrationEventHandler<OrderCancelledIntegrationEvent>
{
    public override async Task Handle(
        OrderCancelledIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new ReleaseOrderStockCommand(integrationEvent.OrderId, integrationEvent.OrderNumber),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(ReleaseOrderStockCommand), result.Error);
        }
    }
}

public sealed record ReleaseOrderStockCommand(Guid OrderId, string OrderNumber);

internal sealed class ReleaseOrderStockCommandHandler(
    TimeProvider timeProvider,
    InventoryDbContext dbContext)
{
    public async Task<Result> Handle(
        ReleaseOrderStockCommand command,
        CancellationToken cancellationToken = default)
    {
        await dbContext.LockOrderAsync(command.OrderId, cancellationToken);
        await dbContext.RecordCancellationAsync(command.OrderId, cancellationToken);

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

        if (!reservation.MarkReleased(utcNow))
        {
            return Result.Success();
        }

        foreach (StockReservationLine line in reservation.Lines)
        {
            if (lockedItems.TryGetValue(line.ProductId, out StockItem? stockItem))
            {
                StockMovement movement = stockItem.ReleaseReservation(line.Quantity, command.OrderNumber, utcNow);
                dbContext.StockMovements.Add(movement);
            }
        }

        await dbContext.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}
