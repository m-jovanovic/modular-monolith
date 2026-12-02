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
using Orbit.Modules.Inventory.IntegrationEvents;
using Orbit.Modules.Orders.IntegrationEvents;
using Orbit.Modules.Shipments.Domain.Shipments;
using Orbit.Modules.Shipments.IntegrationEvents;

namespace Orbit.Modules.Shipments.Application;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}

public sealed record ShipmentItemResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string ProductName,
    int Quantity);

public sealed record ShipmentResponse(
    Guid Id,
    string ShipmentNumber,
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    string Status,
    string? Carrier,
    string? TrackingCode,
    DateTime CreatedAtUtc,
    DateTime? DispatchedAtUtc,
    DateTime? DeliveredAtUtc,
    IReadOnlyCollection<ShipmentItemResponse> Items);

// 1. CreateShipmentForOrderCommand (triggered from OrderStockReservedIntegrationEvent)
public sealed record CreateShipmentForOrderCommand(
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<ShipmentItemInput> Items) : ICommand<Guid>;

internal sealed class CreateShipmentForOrderCommandHandler(
    IShipmentRepository shipmentRepository,
    IDateTimeProvider dateTimeProvider,
    IShipmentsUnitOfWork unitOfWork) : ICommandHandler<CreateShipmentForOrderCommand, Guid>
{
    public async Task<Result<Guid>> Handle(
        CreateShipmentForOrderCommand command,
        CancellationToken cancellationToken = default)
    {
        Shipment? existing = await shipmentRepository.GetByOrderIdAsync(command.OrderId, cancellationToken);
        if (existing is not null)
        {
            return existing.Id;
        }

        Shipment shipment = Shipment.Create(
            command.OrderId,
            command.OrderNumber,
            command.RecipientName,
            command.ShippingStreet,
            command.ShippingCity,
            command.ShippingCountry,
            command.ShippingPostalCode,
            command.Items,
            dateTimeProvider.UtcNow);

        shipmentRepository.Insert(shipment);
        await unitOfWork.SaveChangesAsync(cancellationToken);

        return shipment.Id;
    }
}

// 2. Warehouse Lifecycle Commands (StartPicking, MarkPacked, DispatchShipment, ConfirmDelivery, CancelOrderShipment)
public sealed record StartShipmentPickingCommand(Guid ShipmentId) : ICommand;

internal sealed class StartShipmentPickingCommandValidator : AbstractValidator<StartShipmentPickingCommand>
{
    public StartShipmentPickingCommandValidator() => RuleFor(c => c.ShipmentId).NotEmpty();
}

internal sealed class StartShipmentPickingCommandHandler(
    IShipmentRepository shipmentRepository,
    IDateTimeProvider dateTimeProvider,
    IShipmentsUnitOfWork unitOfWork) : ICommandHandler<StartShipmentPickingCommand>
{
    public async Task<Result> Handle(
        StartShipmentPickingCommand command,
        CancellationToken cancellationToken = default)
    {
        Shipment? shipment = await shipmentRepository.GetByIdAsync(command.ShipmentId, cancellationToken);
        if (shipment is null)
        {
            return Result.Failure(ShipmentErrors.NotFound(command.ShipmentId));
        }

        Result result = shipment.StartPicking(dateTimeProvider.UtcNow);
        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

public sealed record MarkShipmentPackedCommand(Guid ShipmentId) : ICommand;

internal sealed class MarkShipmentPackedCommandValidator : AbstractValidator<MarkShipmentPackedCommand>
{
    public MarkShipmentPackedCommandValidator() => RuleFor(c => c.ShipmentId).NotEmpty();
}

internal sealed class MarkShipmentPackedCommandHandler(
    IShipmentRepository shipmentRepository,
    IDateTimeProvider dateTimeProvider,
    IShipmentsUnitOfWork unitOfWork) : ICommandHandler<MarkShipmentPackedCommand>
{
    public async Task<Result> Handle(
        MarkShipmentPackedCommand command,
        CancellationToken cancellationToken = default)
    {
        Shipment? shipment = await shipmentRepository.GetByIdAsync(command.ShipmentId, cancellationToken);
        if (shipment is null)
        {
            return Result.Failure(ShipmentErrors.NotFound(command.ShipmentId));
        }

        Result result = shipment.MarkPacked(dateTimeProvider.UtcNow);
        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

public sealed record DispatchShipmentCommand(
    Guid ShipmentId,
    string Carrier,
    string? TrackingCode) : ICommand;

internal sealed class DispatchShipmentCommandValidator : AbstractValidator<DispatchShipmentCommand>
{
    public DispatchShipmentCommandValidator()
    {
        RuleFor(c => c.ShipmentId).NotEmpty();
        RuleFor(c => c.Carrier).NotEmpty().MaximumLength(80);
        RuleFor(c => c.TrackingCode).MaximumLength(80);
    }
}

internal sealed class DispatchShipmentCommandHandler(
    IShipmentRepository shipmentRepository,
    IDateTimeProvider dateTimeProvider,
    IShipmentsUnitOfWork unitOfWork) : ICommandHandler<DispatchShipmentCommand>
{
    public async Task<Result> Handle(
        DispatchShipmentCommand command,
        CancellationToken cancellationToken = default)
    {
        Shipment? shipment = await shipmentRepository.GetByIdAsync(command.ShipmentId, cancellationToken);
        if (shipment is null)
        {
            return Result.Failure(ShipmentErrors.NotFound(command.ShipmentId));
        }

        Result result = shipment.Dispatch(command.Carrier, command.TrackingCode, dateTimeProvider.UtcNow);
        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

public sealed record ConfirmShipmentDeliveryCommand(Guid ShipmentId) : ICommand;

internal sealed class ConfirmShipmentDeliveryCommandValidator : AbstractValidator<ConfirmShipmentDeliveryCommand>
{
    public ConfirmShipmentDeliveryCommandValidator() => RuleFor(c => c.ShipmentId).NotEmpty();
}

internal sealed class ConfirmShipmentDeliveryCommandHandler(
    IShipmentRepository shipmentRepository,
    IDateTimeProvider dateTimeProvider,
    IShipmentsUnitOfWork unitOfWork) : ICommandHandler<ConfirmShipmentDeliveryCommand>
{
    public async Task<Result> Handle(
        ConfirmShipmentDeliveryCommand command,
        CancellationToken cancellationToken = default)
    {
        Shipment? shipment = await shipmentRepository.GetByIdAsync(command.ShipmentId, cancellationToken);
        if (shipment is null)
        {
            return Result.Failure(ShipmentErrors.NotFound(command.ShipmentId));
        }

        Result result = shipment.ConfirmDelivery(dateTimeProvider.UtcNow);
        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

public sealed record CancelShipmentByOrderCommand(Guid OrderId) : ICommand;

internal sealed class CancelShipmentByOrderCommandHandler(
    IShipmentRepository shipmentRepository,
    IDateTimeProvider dateTimeProvider,
    IShipmentsUnitOfWork unitOfWork) : ICommandHandler<CancelShipmentByOrderCommand>
{
    public async Task<Result> Handle(
        CancelShipmentByOrderCommand command,
        CancellationToken cancellationToken = default)
    {
        Shipment? shipment = await shipmentRepository.GetByOrderIdAsync(command.OrderId, cancellationToken);
        if (shipment is null)
        {
            return Result.Success();
        }

        Result result = shipment.CancelBeforeDispatch(dateTimeProvider.UtcNow);
        if (result.IsFailure)
        {
            // If already dispatched, keep shipment active and preserve warehouse integrity.
            return Result.Success();
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

// 3. Domain Event Handlers (Outbox -> EventBus)
internal sealed class ShipmentDispatchedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ShipmentDispatchedDomainEvent>
{
    public override async Task Handle(
        ShipmentDispatchedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ShipmentDispatchedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ShipmentId,
                domainEvent.ShipmentNumber,
                domainEvent.OrderId,
                domainEvent.Carrier,
                domainEvent.TrackingCode),
            cancellationToken);
    }
}

internal sealed class ShipmentDeliveredDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<ShipmentDeliveredDomainEvent>
{
    public override async Task Handle(
        ShipmentDeliveredDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new ShipmentDeliveredIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.ShipmentId,
                domainEvent.ShipmentNumber,
                domainEvent.OrderId,
                domainEvent.DeliveredAtUtc),
            cancellationToken);
    }
}

// 4. Integration Event Handlers (Inbound from Inventory & Orders)
public sealed class OrderStockReservedIntegrationEventHandler(
    ICommandHandler<CreateShipmentForOrderCommand, Guid> handler)
    : IntegrationEventHandler<OrderStockReservedIntegrationEvent>
{
    public override async Task Handle(
        OrderStockReservedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        ShipmentItemInput[] items = integrationEvent.ReservedItems
            .Select(i => new ShipmentItemInput(i.ProductId, i.Sku, i.ProductName, i.Quantity))
            .ToArray();

        Result<Guid> result = await handler.Handle(
            new CreateShipmentForOrderCommand(
                integrationEvent.OrderId,
                integrationEvent.OrderNumber,
                integrationEvent.RecipientName,
                integrationEvent.ShippingStreet,
                integrationEvent.ShippingCity,
                integrationEvent.ShippingCountry,
                integrationEvent.ShippingPostalCode,
                items),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(CreateShipmentForOrderCommand), result.Error);
        }
    }
}

public sealed class OrderCancelledIntegrationEventHandler(
    ICommandHandler<CancelShipmentByOrderCommand> handler)
    : IntegrationEventHandler<OrderCancelledIntegrationEvent>
{
    public override async Task Handle(
        OrderCancelledIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new CancelShipmentByOrderCommand(integrationEvent.OrderId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(CancelShipmentByOrderCommand), result.Error);
        }
    }
}

// 5. Dapper Queries (strictly scoped to shipments schema)
public sealed record GetShipmentsQuery(string? Status = null) : IQuery<IReadOnlyCollection<ShipmentResponse>>;

internal sealed class GetShipmentsQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetShipmentsQuery, IReadOnlyCollection<ShipmentResponse>>
{
    public async Task<Result<IReadOnlyCollection<ShipmentResponse>>> Handle(
        GetShipmentsQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                s.id AS Id,
                s.shipment_number AS ShipmentNumber,
                s.order_id AS OrderId,
                s.order_number AS OrderNumber,
                s.recipient_name AS RecipientName,
                s.shipping_street AS ShippingStreet,
                s.shipping_city AS ShippingCity,
                s.shipping_country AS ShippingCountry,
                s.shipping_postal_code AS ShippingPostalCode,
                s.status AS Status,
                s.carrier AS Carrier,
                s.tracking_code AS TrackingCode,
                s.created_at_utc AS CreatedAtUtc,
                s.dispatched_at_utc AS DispatchedAtUtc,
                s.delivered_at_utc AS DeliveredAtUtc
            FROM shipments.shipments s
            WHERE (@Status IS NULL OR s.status = @Status)
            ORDER BY s.created_at_utc DESC
            LIMIT 100
            """;

        ShipmentHeadRow[] heads = (await connection.QueryAsync<ShipmentHeadRow>(
            sql,
            new { Status = string.IsNullOrWhiteSpace(query.Status) ? null : query.Status.Trim() })).ToArray();

        if (heads.Length == 0)
        {
            return Result.Success<IReadOnlyCollection<ShipmentResponse>>([]);
        }

        Guid[] shipmentIds = heads.Select(h => h.Id).ToArray();
        const string itemsSql =
            """
            SELECT
                si.shipment_id AS ShipmentId,
                si.id AS Id,
                si.product_id AS ProductId,
                si.sku AS Sku,
                si.product_name AS ProductName,
                si.quantity AS Quantity
            FROM shipments.shipment_items si
            WHERE si.shipment_id = ANY(@ShipmentIds)
            ORDER BY si.sku ASC
            """;

        IEnumerable<ShipmentItemWithParentRow> itemRows =
            await connection.QueryAsync<ShipmentItemWithParentRow>(itemsSql, new { ShipmentIds = shipmentIds });

        ILookup<Guid, ShipmentItemResponse> itemsByShipment = itemRows.ToLookup(
            r => r.ShipmentId,
            r => new ShipmentItemResponse(r.Id, r.ProductId, r.Sku, r.ProductName, r.Quantity));

        ShipmentResponse[] result = heads
            .Select(h => h.ToResponse(itemsByShipment[h.Id].ToArray()))
            .ToArray();

        return Result.Success<IReadOnlyCollection<ShipmentResponse>>(result);
    }

    internal sealed class ShipmentHeadRow
    {
        public Guid Id { get; init; }
        public string ShipmentNumber { get; init; } = string.Empty;
        public Guid OrderId { get; init; }
        public string OrderNumber { get; init; } = string.Empty;
        public string RecipientName { get; init; } = string.Empty;
        public string ShippingStreet { get; init; } = string.Empty;
        public string ShippingCity { get; init; } = string.Empty;
        public string ShippingCountry { get; init; } = string.Empty;
        public string ShippingPostalCode { get; init; } = string.Empty;
        public string Status { get; init; } = string.Empty;
        public string? Carrier { get; init; }
        public string? TrackingCode { get; init; }
        public DateTime CreatedAtUtc { get; init; }
        public DateTime? DispatchedAtUtc { get; init; }
        public DateTime? DeliveredAtUtc { get; init; }

        public ShipmentResponse ToResponse(IReadOnlyCollection<ShipmentItemResponse> items) =>
            new(
                Id,
                ShipmentNumber,
                OrderId,
                OrderNumber,
                RecipientName,
                ShippingStreet,
                ShippingCity,
                ShippingCountry,
                ShippingPostalCode,
                Status,
                Carrier,
                TrackingCode,
                CreatedAtUtc,
                DispatchedAtUtc,
                DeliveredAtUtc,
                items);
    }

    private sealed class ShipmentItemWithParentRow
    {
        public Guid ShipmentId { get; init; }
        public Guid Id { get; init; }
        public Guid ProductId { get; init; }
        public string Sku { get; init; } = string.Empty;
        public string ProductName { get; init; } = string.Empty;
        public int Quantity { get; init; }
    }
}

public sealed record GetShipmentByIdQuery(Guid ShipmentId) : IQuery<ShipmentResponse>;

internal sealed class GetShipmentByIdQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetShipmentByIdQuery, ShipmentResponse>
{
    public async Task<Result<ShipmentResponse>> Handle(
        GetShipmentByIdQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                s.id AS Id,
                s.shipment_number AS ShipmentNumber,
                s.order_id AS OrderId,
                s.order_number AS OrderNumber,
                s.recipient_name AS RecipientName,
                s.shipping_street AS ShippingStreet,
                s.shipping_city AS ShippingCity,
                s.shipping_country AS ShippingCountry,
                s.shipping_postal_code AS ShippingPostalCode,
                s.status AS Status,
                s.carrier AS Carrier,
                s.tracking_code AS TrackingCode,
                s.created_at_utc AS CreatedAtUtc,
                s.dispatched_at_utc AS DispatchedAtUtc,
                s.delivered_at_utc AS DeliveredAtUtc
            FROM shipments.shipments s
            WHERE s.id = @ShipmentId;

            SELECT
                si.id AS Id,
                si.product_id AS ProductId,
                si.sku AS Sku,
                si.product_name AS ProductName,
                si.quantity AS Quantity
            FROM shipments.shipment_items si
            WHERE si.shipment_id = @ShipmentId
            ORDER BY si.sku ASC;
            """;

        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(sql, query);
        GetShipmentsQueryHandler.ShipmentHeadRow? head =
            await multi.ReadSingleOrDefaultAsync<GetShipmentsQueryHandler.ShipmentHeadRow>();

        if (head is null)
        {
            return Result.Failure<ShipmentResponse>(ShipmentErrors.NotFound(query.ShipmentId));
        }

        ShipmentItemResponse[] items = (await multi.ReadAsync<ShipmentItemResponse>()).ToArray();
        return head.ToResponse(items);
    }
}
