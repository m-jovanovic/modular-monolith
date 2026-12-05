using Microsoft.EntityFrameworkCore;
using ModularMonolith.Common;
using ModularMonolith.Common.Domain;
using ModularMonolith.Common.EventBus;
using ModularMonolith.Common.Outbox;
using ModularMonolith.Modules.Inventory.Contracts;
using ModularMonolith.Modules.Inventory.Database;
using ModularMonolith.Modules.Inventory.Domain.Reservations;
using ModularMonolith.Modules.Inventory.Domain.Stock;
using ModularMonolith.Modules.Orders.Contracts;

namespace ModularMonolith.Modules.Inventory.Features.Reservations;

public sealed record ReserveOrderStockCommand(
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<ReserveOrderStockLine> Lines,
    Guid? CustomerId = null);

public sealed record ReserveOrderStockLine(Guid ProductId, string Sku, string ProductName, int Quantity);

internal sealed class ReserveOrderStockCommandHandler(
    TimeProvider timeProvider,
    InventoryDbContext dbContext)
{
    public async Task<Result> Handle(
        ReserveOrderStockCommand command,
        CancellationToken cancellationToken = default)
    {
        await dbContext.LockOrderAsync(command.OrderId, cancellationToken);
        if (await dbContext.WasOrderCancelledAsync(command.OrderId, cancellationToken))
        {
            return Result.Success();
        }

        StockReservation? existing = await dbContext.StockReservations.Include(r => r.Lines).SingleOrDefaultAsync(r => r.OrderId == command.OrderId, cancellationToken);
        if (existing is not null)
        {
            return Result.Success();
        }

        DateTime utcNow = timeProvider.GetUtcNow().UtcDateTime;
        Guid[] distinctProductIds = command.Lines
            .Select(l => l.ProductId)
            .Distinct()
            .OrderBy(id => id)
            .ToArray();

        IReadOnlyDictionary<Guid, StockItem> lockedItems =
            await dbContext.GetStockItemsForUpdateAsync(distinctProductIds, cancellationToken);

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

            dbContext.StockReservations.Add(rejected);
            await dbContext.SaveChangesAsync(cancellationToken);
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

            dbContext.StockMovements.Add(reserveMovement);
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

        dbContext.StockReservations.Add(reservation);
        await dbContext.SaveChangesAsync(cancellationToken);

        return Result.Success();
    }
}

internal sealed class OrderStockRejectedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<OrderStockRejectedDomainEvent>
{
    public override async Task Handle(
        OrderStockRejectedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new OrderStockRejectedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.OrderId,
                domainEvent.OrderNumber,
                domainEvent.Reason),
            cancellationToken);
    }
}

internal sealed class OrderStockReservedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<OrderStockReservedDomainEvent>
{
    public override async Task Handle(
        OrderStockReservedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        ReservedOrderLineContract[] lines = domainEvent.ReservedItems
            .Select(i => new ReservedOrderLineContract(i.ProductId, i.Sku, i.ProductName, i.Quantity))
            .ToArray();

        await eventBus.PublishAsync(
            new OrderStockReservedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.OrderId,
                domainEvent.OrderNumber,
                domainEvent.RecipientName,
                domainEvent.ShippingStreet,
                domainEvent.ShippingCity,
                domainEvent.ShippingCountry,
                domainEvent.ShippingPostalCode,
                lines,
                domainEvent.CustomerId),
            cancellationToken);
    }
}

internal sealed class OrderPlacedIntegrationEventHandler(
    ReserveOrderStockCommandHandler handler)
    : IntegrationEventHandler<OrderPlacedIntegrationEvent>
{
    public override async Task Handle(
        OrderPlacedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        ReserveOrderStockLine[] lines = integrationEvent.Items
            .Select(i => new ReserveOrderStockLine(i.ProductId, i.Sku, i.ProductName, i.Quantity))
            .ToArray();

        Result result = await handler.Handle(
            new ReserveOrderStockCommand(
                integrationEvent.OrderId,
                integrationEvent.OrderNumber,
                integrationEvent.RecipientName ?? integrationEvent.CustomerName,
                integrationEvent.ShippingStreet,
                integrationEvent.ShippingCity,
                integrationEvent.ShippingCountry,
                integrationEvent.ShippingPostalCode,
                lines,
                integrationEvent.CustomerId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new AppException(nameof(ReserveOrderStockCommand), result.Error);
        }
    }
}
