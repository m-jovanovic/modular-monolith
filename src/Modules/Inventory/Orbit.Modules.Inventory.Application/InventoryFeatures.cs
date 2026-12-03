using System.Data.Common;
using System.Reflection;
using Dapper;
using FluentValidation;
using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Domain;
using Orbit.Modules.Catalog.IntegrationEvents;
using Orbit.Modules.Inventory.Domain.Stock;
using Orbit.Modules.Inventory.IntegrationEvents;
using Orbit.Modules.Orders.IntegrationEvents;
using Orbit.Modules.Shipments.IntegrationEvents;

namespace Orbit.Modules.Inventory.Application;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}

public sealed record StockItemResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string ProductName,
    int QuantityOnHand,
    int QuantityReserved,
    int AvailableQuantity,
    int ReorderThreshold,
    bool IsLowStock,
    bool IsDiscontinued,
    DateTime UpdatedAtUtc);

public sealed record StockMovementResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string MovementType,
    int QuantityDelta,
    string Reference,
    DateTime OccurredAtUtc);

// 1. ProvisionStockItemCommand (triggered when Catalog publishes a product)
public sealed record ProvisionStockItemCommand(
    Guid ProductId,
    string Sku,
    string ProductName,
    int InitialQuantity,
    int ReorderThreshold) : ICommand;

internal sealed class ProvisionStockItemCommandValidator : AbstractValidator<ProvisionStockItemCommand>
{
    public ProvisionStockItemCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Sku).NotEmpty();
        RuleFor(c => c.ProductName).NotEmpty();
        RuleFor(c => c.InitialQuantity).GreaterThanOrEqualTo(0);
        RuleFor(c => c.ReorderThreshold).GreaterThanOrEqualTo(0);
    }
}

internal sealed class ProvisionStockItemCommandHandler(
    IStockRepository stockRepository,
    IDateTimeProvider dateTimeProvider,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<ProvisionStockItemCommand>
{
    public async Task<Result> Handle(
        ProvisionStockItemCommand command,
        CancellationToken cancellationToken = default)
    {
        StockItem? existing = await stockRepository.GetByProductIdAsync(command.ProductId, cancellationToken);
        if (existing is not null)
        {
            return Result.Success();
        }

        (StockItem item, StockMovement? initialMovement) = StockItem.Provision(
            command.ProductId,
            command.Sku,
            command.ProductName,
            command.InitialQuantity,
            command.ReorderThreshold,
            dateTimeProvider.UtcNow);

        stockRepository.InsertStockItem(item);
        if (initialMovement is not null)
        {
            stockRepository.InsertMovement(initialMovement);
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

// 2. RestockItemCommand
public sealed record RestockItemCommand(Guid ProductId, int Quantity, string Reference) : ICommand;

internal sealed class RestockItemCommandValidator : AbstractValidator<RestockItemCommand>
{
    public RestockItemCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Quantity).GreaterThan(0);
        RuleFor(c => c.Reference).MaximumLength(250);
    }
}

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

// 3. AdjustStockCommand
public sealed record AdjustStockCommand(
    Guid ProductId,
    int QuantityDelta,
    int? ReorderThreshold,
    string Reason) : ICommand;

internal sealed class AdjustStockCommandValidator : AbstractValidator<AdjustStockCommand>
{
    public AdjustStockCommandValidator()
    {
        RuleFor(c => c.ProductId).NotEmpty();
        RuleFor(c => c.Reason).NotEmpty().MaximumLength(250);
    }
}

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

// 4. ReserveOrderStockCommand (atomic multi-line reservation with FOR UPDATE row locks)
public sealed record ReserveOrderStockLine(Guid ProductId, string Sku, string ProductName, int Quantity);

public sealed record ReserveOrderStockCommand(
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<ReserveOrderStockLine> Lines) : ICommand;

internal sealed class ReserveOrderStockCommandHandler(
    IStockRepository stockRepository,
    IDateTimeProvider dateTimeProvider,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<ReserveOrderStockCommand>
{
    public async Task<Result> Handle(
        ReserveOrderStockCommand command,
        CancellationToken cancellationToken = default)
    {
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
            utcNow);

        stockRepository.InsertReservation(reservation);
        await unitOfWork.SaveChangesAsync(cancellationToken);

        return Result.Success();
    }
}

// 5. ReleaseOrderStockCommand & CommitDispatchedStockCommand & MarkProductDiscontinuedInStockCommand
public sealed record ReleaseOrderStockCommand(Guid OrderId, string OrderNumber) : ICommand;

internal sealed class ReleaseOrderStockCommandHandler(
    IStockRepository stockRepository,
    IDateTimeProvider dateTimeProvider,
    IInventoryUnitOfWork unitOfWork) : ICommandHandler<ReleaseOrderStockCommand>
{
    public async Task<Result> Handle(
        ReleaseOrderStockCommand command,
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

public sealed record CommitDispatchedStockCommand(Guid OrderId, string ShipmentNumber) : ICommand;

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

public sealed record MarkStockDiscontinuedCommand(Guid ProductId) : ICommand;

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

// 6. Domain Event Handlers (Outbox -> EventBus)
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
                lines),
            cancellationToken);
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

internal sealed class LowStockDetectedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<LowStockDetectedDomainEvent>
{
    public override async Task Handle(
        LowStockDetectedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new LowStockDetectedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ProductId,
                domainEvent.Sku,
                domainEvent.ProductName,
                domainEvent.AvailableQuantity,
                domainEvent.ReorderThreshold),
            cancellationToken);
    }
}

// 7. Integration Event Handlers (Inbound from Catalog, Orders, Shipments)
public sealed class ProductPublishedIntegrationEventHandler(
    ICommandHandler<ProvisionStockItemCommand> handler)
    : IntegrationEventHandler<ProductPublishedIntegrationEvent>
{
    public override async Task Handle(
        ProductPublishedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new ProvisionStockItemCommand(
                integrationEvent.ProductId,
                integrationEvent.Sku,
                integrationEvent.Name,
                integrationEvent.InitialStockQuantity,
                integrationEvent.ReorderThreshold),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(ProvisionStockItemCommand), result.Error);
        }
    }
}

public sealed class ProductDiscontinuedIntegrationEventHandler(
    ICommandHandler<MarkStockDiscontinuedCommand> handler)
    : IntegrationEventHandler<ProductDiscontinuedIntegrationEvent>
{
    public override async Task Handle(
        ProductDiscontinuedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new MarkStockDiscontinuedCommand(integrationEvent.ProductId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(MarkStockDiscontinuedCommand), result.Error);
        }
    }
}

public sealed class OrderPlacedIntegrationEventHandler(
    ICommandHandler<ReserveOrderStockCommand> handler)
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
                integrationEvent.CustomerName,
                integrationEvent.ShippingStreet,
                integrationEvent.ShippingCity,
                integrationEvent.ShippingCountry,
                integrationEvent.ShippingPostalCode,
                lines),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(ReserveOrderStockCommand), result.Error);
        }
    }
}

public sealed class OrderCancelledIntegrationEventHandler(
    ICommandHandler<ReleaseOrderStockCommand> handler)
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

public sealed class ShipmentDispatchedIntegrationEventHandler(
    ICommandHandler<CommitDispatchedStockCommand> handler)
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

// 8. Dapper Queries (strictly scoped to inventory schema)
public sealed record GetStockItemsQuery(bool LowStockOnly = false) : IQuery<IReadOnlyCollection<StockItemResponse>>;

internal sealed class GetStockItemsQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetStockItemsQuery, IReadOnlyCollection<StockItemResponse>>
{
    public async Task<Result<IReadOnlyCollection<StockItemResponse>>> Handle(
        GetStockItemsQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                s.id AS Id,
                s.product_id AS ProductId,
                s.sku AS Sku,
                s.product_name AS ProductName,
                s.quantity_on_hand AS QuantityOnHand,
                s.quantity_reserved AS QuantityReserved,
                (s.quantity_on_hand - s.quantity_reserved) AS AvailableQuantity,
                s.reorder_threshold AS ReorderThreshold,
                ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) AS IsLowStock,
                s.is_discontinued AS IsDiscontinued,
                s.updated_at_utc AS UpdatedAtUtc
            FROM inventory.stock_items s
            WHERE (NOT @LowStockOnly OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))
            ORDER BY s.sku ASC
            """;

        StockItemResponse[] items = (await connection.QueryAsync<StockItemResponse>(sql, query)).ToArray();
        return Result.Success<IReadOnlyCollection<StockItemResponse>>(items);
    }
}

public sealed record GetStockByProductQuery(Guid ProductId) : IQuery<StockItemResponse>;

internal sealed class GetStockByProductQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetStockByProductQuery, StockItemResponse>
{
    public async Task<Result<StockItemResponse>> Handle(
        GetStockByProductQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                s.id AS Id,
                s.product_id AS ProductId,
                s.sku AS Sku,
                s.product_name AS ProductName,
                s.quantity_on_hand AS QuantityOnHand,
                s.quantity_reserved AS QuantityReserved,
                (s.quantity_on_hand - s.quantity_reserved) AS AvailableQuantity,
                s.reorder_threshold AS ReorderThreshold,
                ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) AS IsLowStock,
                s.is_discontinued AS IsDiscontinued,
                s.updated_at_utc AS UpdatedAtUtc
            FROM inventory.stock_items s
            WHERE s.product_id = @ProductId
            """;

        StockItemResponse? item = await connection.QuerySingleOrDefaultAsync<StockItemResponse>(sql, query);
        return item is null
            ? Result.Failure<StockItemResponse>(InventoryErrors.StockItemNotFound(query.ProductId))
            : item;
    }
}

public sealed record GetStockMovementsQuery(Guid? ProductId = null, int Limit = 50)
    : IQuery<IReadOnlyCollection<StockMovementResponse>>;

internal sealed class GetStockMovementsQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetStockMovementsQuery, IReadOnlyCollection<StockMovementResponse>>
{
    public async Task<Result<IReadOnlyCollection<StockMovementResponse>>> Handle(
        GetStockMovementsQuery query,
        CancellationToken cancellationToken = default)
    {
        int limit = Math.Clamp(query.Limit, 1, 200);
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                m.id AS Id,
                m.product_id AS ProductId,
                m.sku AS Sku,
                m.movement_type AS MovementType,
                m.quantity_delta AS QuantityDelta,
                m.reference AS Reference,
                m.occurred_at_utc AS OccurredAtUtc
            FROM inventory.stock_movements m
            WHERE (@ProductId IS NULL OR m.product_id = @ProductId)
            ORDER BY m.occurred_at_utc DESC
            LIMIT @Limit
            """;

        StockMovementResponse[] movements = (await connection.QueryAsync<StockMovementResponse>(
            sql,
            new { query.ProductId, Limit = limit })).ToArray();

        return Result.Success<IReadOnlyCollection<StockMovementResponse>>(movements);
    }
}
