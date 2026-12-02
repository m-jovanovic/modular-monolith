using System.Data.Common;
using System.Reflection;
using Dapper;
using FluentValidation;
using Orbit.Common.Application.Clock;
using Orbit.Common.Application.Data;
using Orbit.Common.Application.EventBus;
using Orbit.Common.Application.Exceptions;
using Orbit.Common.Application.Messaging;
using Orbit.Common.Application.Paging;
using Orbit.Common.Domain;
using Orbit.Modules.Catalog.PublicApi;
using Orbit.Modules.Inventory.IntegrationEvents;
using Orbit.Modules.Orders.Domain.Orders;
using Orbit.Modules.Orders.IntegrationEvents;
using Orbit.Modules.Shipments.IntegrationEvents;
using Orbit.Modules.Users.IntegrationEvents;

namespace Orbit.Modules.Orders.Application;

public static class AssemblyReference
{
    public static readonly Assembly Assembly = typeof(AssemblyReference).Assembly;
}

public sealed record OrderItemResponse(
    Guid Id,
    Guid ProductId,
    string Sku,
    string ProductName,
    int Quantity,
    decimal UnitPrice,
    decimal LineTotal);

public sealed record OrderResponse(
    Guid Id,
    string OrderNumber,
    Guid CustomerId,
    string CustomerName,
    string CustomerEmail,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    string Currency,
    decimal TotalAmount,
    string Status,
    string? Carrier,
    string? TrackingCode,
    string? RejectionReason,
    string? CancellationReason,
    DateTime CreatedAtUtc,
    DateTime UpdatedAtUtc,
    IReadOnlyCollection<OrderItemResponse> Items);

public sealed record OrdersOverviewResponse(
    int TotalOrders,
    int PendingStockCount,
    int ConfirmedCount,
    int ShippedCount,
    int DeliveredCount,
    int RejectedOrCancelledCount,
    decimal ConfirmedRevenue);

// 1. Customer Sync Commands (from Users IntegrationEvents)
public sealed record UpsertCustomerCommand(
    Guid CustomerId,
    string Email,
    string FirstName,
    string LastName) : ICommand;

internal sealed class UpsertCustomerCommandHandler(
    ICustomerRepository customerRepository,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<UpsertCustomerCommand>
{
    public async Task<Result> Handle(UpsertCustomerCommand command, CancellationToken cancellationToken = default)
    {
        Customer? existing = await customerRepository.GetByIdAsync(command.CustomerId, cancellationToken);
        if (existing is null)
        {
            Customer created = Customer.Create(
                command.CustomerId,
                command.Email,
                command.FirstName,
                command.LastName,
                dateTimeProvider.UtcNow);
            customerRepository.Insert(created);
        }
        else
        {
            existing.UpdateName(command.FirstName, command.LastName);
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

// 2. PlaceOrderCommand (validates SKUs & snapshots pricing via Catalog PublicApi)
public sealed record PlaceOrderLineRequest(Guid ProductId, int Quantity);

public sealed record PlaceOrderCommand(
    Guid CustomerId,
    string? FallbackEmail,
    string? FallbackCustomerName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<PlaceOrderLineRequest> Items) : ICommand<Guid>;

internal sealed class PlaceOrderCommandValidator : AbstractValidator<PlaceOrderCommand>
{
    public PlaceOrderCommandValidator()
    {
        RuleFor(c => c.CustomerId).NotEmpty();
        RuleFor(c => c.ShippingStreet).NotEmpty().MaximumLength(250);
        RuleFor(c => c.ShippingCity).NotEmpty().MaximumLength(100);
        RuleFor(c => c.ShippingCountry).NotEmpty().MaximumLength(100);
        RuleFor(c => c.ShippingPostalCode).NotEmpty().MaximumLength(30);
        RuleFor(c => c.Items).NotEmpty();
        RuleForEach(c => c.Items).ChildRules(line =>
        {
            line.RuleFor(x => x.ProductId).NotEmpty();
            line.RuleFor(x => x.Quantity).GreaterThan(0).LessThanOrEqualTo(10_000);
        });
    }
}

internal sealed class PlaceOrderCommandHandler(
    ICustomerRepository customerRepository,
    IOrderRepository orderRepository,
    ICatalogPublicApi catalogPublicApi,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<PlaceOrderCommand, Guid>
{
    public async Task<Result<Guid>> Handle(PlaceOrderCommand command, CancellationToken cancellationToken = default)
    {
        DateTime utcNow = dateTimeProvider.UtcNow;

        Customer? customer = await customerRepository.GetByIdAsync(command.CustomerId, cancellationToken);
        if (customer is null)
        {
            if (string.IsNullOrWhiteSpace(command.FallbackEmail))
            {
                return Result.Failure<Guid>(OrderErrors.CustomerNotFound(command.CustomerId));
            }

            string fallbackName = string.IsNullOrWhiteSpace(command.FallbackCustomerName)
                ? command.FallbackEmail.Split('@')[0]
                : command.FallbackCustomerName;

            customer = Customer.Create(
                command.CustomerId,
                command.FallbackEmail,
                fallbackName,
                string.Empty,
                utcNow);

            customerRepository.Insert(customer);
        }

        // Consolidate duplicate product lines if present
        PlaceOrderLineRequest[] consolidatedLines = command.Items
            .GroupBy(i => i.ProductId)
            .Select(g => new PlaceOrderLineRequest(g.Key, g.Sum(x => x.Quantity)))
            .ToArray();

        Guid[] productIds = consolidatedLines.Select(l => l.ProductId).ToArray();
        IReadOnlyDictionary<Guid, ProductSnapshot> products =
            await catalogPublicApi.GetActiveProductsByIdsAsync(productIds, cancellationToken);

        List<OrderLineSnapshot> snapshots = [];
        string? orderCurrency = null;

        foreach (PlaceOrderLineRequest requested in consolidatedLines)
        {
            if (!products.TryGetValue(requested.ProductId, out ProductSnapshot? product))
            {
                return Result.Failure<Guid>(OrderErrors.ProductUnavailable(requested.ProductId));
            }

            orderCurrency ??= product.Currency;
            if (!string.Equals(orderCurrency, product.Currency, StringComparison.OrdinalIgnoreCase))
            {
                return Result.Failure<Guid>(OrderErrors.MixedCurrenciesNotSupported);
            }

            snapshots.Add(new OrderLineSnapshot(
                product.ProductId,
                product.Sku,
                product.Name,
                requested.Quantity,
                product.UnitPrice));
        }

        Result<Order> createResult = Order.Create(
            customer.Id,
            customer.FullName,
            customer.Email,
            command.ShippingStreet,
            command.ShippingCity,
            command.ShippingCountry,
            command.ShippingPostalCode,
            orderCurrency ?? "USD",
            snapshots,
            utcNow);

        if (createResult.IsFailure)
        {
            return Result.Failure<Guid>(createResult.Error);
        }

        orderRepository.Insert(createResult.Value);
        await unitOfWork.SaveChangesAsync(cancellationToken);

        return createResult.Value.Id;
    }
}

// 3. CancelOrderCommand & Async Order State Transition Commands
public sealed record CancelOrderCommand(Guid OrderId, string Reason) : ICommand;

internal sealed class CancelOrderCommandValidator : AbstractValidator<CancelOrderCommand>
{
    public CancelOrderCommandValidator()
    {
        RuleFor(c => c.OrderId).NotEmpty();
        RuleFor(c => c.Reason).MaximumLength(500);
    }
}

internal sealed class CancelOrderCommandHandler(
    IOrderRepository orderRepository,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<CancelOrderCommand>
{
    public async Task<Result> Handle(CancelOrderCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await orderRepository.GetByIdAsync(command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Failure(OrderErrors.NotFound(command.OrderId));
        }

        Result result = order.Cancel(command.Reason, dateTimeProvider.UtcNow);
        if (result.IsFailure)
        {
            return result;
        }

        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

public sealed record ConfirmOrderStockCommand(Guid OrderId) : ICommand;

internal sealed class ConfirmOrderStockCommandHandler(
    IOrderRepository orderRepository,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<ConfirmOrderStockCommand>
{
    public async Task<Result> Handle(ConfirmOrderStockCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await orderRepository.GetByIdAsync(command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.ConfirmStock(dateTimeProvider.UtcNow);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

public sealed record RejectOrderStockCommand(Guid OrderId, string Reason) : ICommand;

internal sealed class RejectOrderStockCommandHandler(
    IOrderRepository orderRepository,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<RejectOrderStockCommand>
{
    public async Task<Result> Handle(RejectOrderStockCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await orderRepository.GetByIdAsync(command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.RejectNoStock(command.Reason, dateTimeProvider.UtcNow);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

public sealed record MarkOrderShippedCommand(Guid OrderId, string Carrier, string TrackingCode) : ICommand;

internal sealed class MarkOrderShippedCommandHandler(
    IOrderRepository orderRepository,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<MarkOrderShippedCommand>
{
    public async Task<Result> Handle(MarkOrderShippedCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await orderRepository.GetByIdAsync(command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.MarkShipped(command.Carrier, command.TrackingCode, dateTimeProvider.UtcNow);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

public sealed record MarkOrderDeliveredCommand(Guid OrderId) : ICommand;

internal sealed class MarkOrderDeliveredCommandHandler(
    IOrderRepository orderRepository,
    IDateTimeProvider dateTimeProvider,
    IOrdersUnitOfWork unitOfWork) : ICommandHandler<MarkOrderDeliveredCommand>
{
    public async Task<Result> Handle(MarkOrderDeliveredCommand command, CancellationToken cancellationToken = default)
    {
        Order? order = await orderRepository.GetByIdAsync(command.OrderId, cancellationToken);
        if (order is null)
        {
            return Result.Success();
        }

        order.MarkDelivered(dateTimeProvider.UtcNow);
        await unitOfWork.SaveChangesAsync(cancellationToken);
        return Result.Success();
    }
}

// 4. Domain Event Handlers (Outbox -> EventBus)
internal sealed class OrderPlacedDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<OrderPlacedDomainEvent>
{
    public override async Task Handle(
        OrderPlacedDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        OrderLineItemContract[] items = domainEvent.Items
            .Select(i => new OrderLineItemContract(i.ProductId, i.Sku, i.ProductName, i.Quantity, i.UnitPrice))
            .ToArray();

        await eventBus.PublishAsync(
            new OrderPlacedIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.OrderId,
                domainEvent.OrderNumber,
                domainEvent.CustomerId,
                domainEvent.CustomerName,
                domainEvent.CustomerEmail,
                domainEvent.ShippingStreet,
                domainEvent.ShippingCity,
                domainEvent.ShippingCountry,
                domainEvent.ShippingPostalCode,
                items),
            cancellationToken);
    }
}

internal sealed class OrderCancelledDomainEventHandler(IEventBus eventBus)
    : DomainEventHandler<OrderCancelledDomainEvent>
{
    public override async Task Handle(
        OrderCancelledDomainEvent domainEvent,
        CancellationToken cancellationToken = default)
    {
        await eventBus.PublishAsync(
            new OrderCancelledIntegrationEvent(
                domainEvent.Id,
                domainEvent.OccurredOnUtc,
                domainEvent.OrderId,
                domainEvent.OrderNumber,
                domainEvent.Reason),
            cancellationToken);
    }
}

// 5. Integration Event Handlers (Inbound from Users, Inventory, Shipments)
public sealed class UserRegisteredIntegrationEventHandler(
    ICommandHandler<UpsertCustomerCommand> handler)
    : IntegrationEventHandler<UserRegisteredIntegrationEvent>
{
    public override async Task Handle(
        UserRegisteredIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new UpsertCustomerCommand(
                integrationEvent.UserId,
                integrationEvent.Email,
                integrationEvent.FirstName,
                integrationEvent.LastName),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(UpsertCustomerCommand), result.Error);
        }
    }
}

public sealed class UserProfileUpdatedIntegrationEventHandler(
    ICustomerRepository customerRepository,
    IOrdersUnitOfWork unitOfWork)
    : IntegrationEventHandler<UserProfileUpdatedIntegrationEvent>
{
    public override async Task Handle(
        UserProfileUpdatedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Customer? existing = await customerRepository.GetByIdAsync(integrationEvent.UserId, cancellationToken);
        if (existing is null)
        {
            return;
        }

        existing.UpdateName(integrationEvent.FirstName, integrationEvent.LastName);
        await unitOfWork.SaveChangesAsync(cancellationToken);
    }
}

public sealed class OrderStockReservedIntegrationEventHandler(
    ICommandHandler<ConfirmOrderStockCommand> handler)
    : IntegrationEventHandler<OrderStockReservedIntegrationEvent>
{
    public override async Task Handle(
        OrderStockReservedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new ConfirmOrderStockCommand(integrationEvent.OrderId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(ConfirmOrderStockCommand), result.Error);
        }
    }
}

public sealed class OrderStockRejectedIntegrationEventHandler(
    ICommandHandler<RejectOrderStockCommand> handler)
    : IntegrationEventHandler<OrderStockRejectedIntegrationEvent>
{
    public override async Task Handle(
        OrderStockRejectedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new RejectOrderStockCommand(integrationEvent.OrderId, integrationEvent.Reason),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(RejectOrderStockCommand), result.Error);
        }
    }
}

public sealed class ShipmentDispatchedIntegrationEventHandler(
    ICommandHandler<MarkOrderShippedCommand> handler)
    : IntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
{
    public override async Task Handle(
        ShipmentDispatchedIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new MarkOrderShippedCommand(
                integrationEvent.OrderId,
                integrationEvent.Carrier,
                integrationEvent.TrackingCode),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(MarkOrderShippedCommand), result.Error);
        }
    }
}

public sealed class ShipmentDeliveredIntegrationEventHandler(
    ICommandHandler<MarkOrderDeliveredCommand> handler)
    : IntegrationEventHandler<ShipmentDeliveredIntegrationEvent>
{
    public override async Task Handle(
        ShipmentDeliveredIntegrationEvent integrationEvent,
        CancellationToken cancellationToken = default)
    {
        Result result = await handler.Handle(
            new MarkOrderDeliveredCommand(integrationEvent.OrderId),
            cancellationToken);

        if (result.IsFailure)
        {
            throw new OrbitException(nameof(MarkOrderDeliveredCommand), result.Error);
        }
    }
}

// 6. Dapper Queries (strictly scoped to orders schema)
public sealed record GetOrderByIdQuery(Guid OrderId) : IQuery<OrderResponse>;

internal sealed class GetOrderByIdQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetOrderByIdQuery, OrderResponse>
{
    public async Task<Result<OrderResponse>> Handle(
        GetOrderByIdQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                o.id AS Id,
                o.order_number AS OrderNumber,
                o.customer_id AS CustomerId,
                o.customer_name AS CustomerName,
                o.customer_email AS CustomerEmail,
                o.shipping_street AS ShippingStreet,
                o.shipping_city AS ShippingCity,
                o.shipping_country AS ShippingCountry,
                o.shipping_postal_code AS ShippingPostalCode,
                o.currency AS Currency,
                o.total_amount AS TotalAmount,
                o.status AS Status,
                o.carrier AS Carrier,
                o.tracking_code AS TrackingCode,
                o.rejection_reason AS RejectionReason,
                o.cancellation_reason AS CancellationReason,
                o.created_at_utc AS CreatedAtUtc,
                o.updated_at_utc AS UpdatedAtUtc
            FROM orders.orders o
            WHERE o.id = @OrderId;

            SELECT
                oi.id AS Id,
                oi.product_id AS ProductId,
                oi.sku AS Sku,
                oi.product_name AS ProductName,
                oi.quantity AS Quantity,
                oi.unit_price AS UnitPrice,
                oi.line_total AS LineTotal
            FROM orders.order_items oi
            WHERE oi.order_id = @OrderId
            ORDER BY oi.sku ASC;
            """;

        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(sql, query);
        OrderHeadRow? head = await multi.ReadSingleOrDefaultAsync<OrderHeadRow>();
        if (head is null)
        {
            return Result.Failure<OrderResponse>(OrderErrors.NotFound(query.OrderId));
        }

        OrderItemResponse[] items = (await multi.ReadAsync<OrderItemResponse>()).ToArray();
        return head.ToResponse(items);
    }

    internal sealed class OrderHeadRow
    {
        public Guid Id { get; init; }
        public string OrderNumber { get; init; } = string.Empty;
        public Guid CustomerId { get; init; }
        public string CustomerName { get; init; } = string.Empty;
        public string CustomerEmail { get; init; } = string.Empty;
        public string ShippingStreet { get; init; } = string.Empty;
        public string ShippingCity { get; init; } = string.Empty;
        public string ShippingCountry { get; init; } = string.Empty;
        public string ShippingPostalCode { get; init; } = string.Empty;
        public string Currency { get; init; } = "USD";
        public decimal TotalAmount { get; init; }
        public string Status { get; init; } = string.Empty;
        public string? Carrier { get; init; }
        public string? TrackingCode { get; init; }
        public string? RejectionReason { get; init; }
        public string? CancellationReason { get; init; }
        public DateTime CreatedAtUtc { get; init; }
        public DateTime UpdatedAtUtc { get; init; }

        public OrderResponse ToResponse(IReadOnlyCollection<OrderItemResponse> items) =>
            new(
                Id,
                OrderNumber,
                CustomerId,
                CustomerName,
                CustomerEmail,
                ShippingStreet,
                ShippingCity,
                ShippingCountry,
                ShippingPostalCode,
                Currency,
                TotalAmount,
                Status,
                Carrier,
                TrackingCode,
                RejectionReason,
                CancellationReason,
                CreatedAtUtc,
                UpdatedAtUtc,
                items);
    }
}

public sealed record GetOrdersQuery(
    Guid? CustomerId,
    string? Status,
    int Page = 1,
    int PageSize = 25) : IQuery<PagedList<OrderResponse>>;

internal sealed class GetOrdersQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetOrdersQuery, PagedList<OrderResponse>>
{
    public async Task<Result<PagedList<OrderResponse>>> Handle(
        GetOrdersQuery query,
        CancellationToken cancellationToken = default)
    {
        int page = Math.Max(1, query.Page);
        int pageSize = Math.Clamp(query.PageSize, 1, 100);
        int offset = (page - 1) * pageSize;

        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT COUNT(*)::int
            FROM orders.orders o
            WHERE (@CustomerId IS NULL OR o.customer_id = @CustomerId)
              AND (@Status IS NULL OR o.status = @Status);

            SELECT
                o.id AS Id,
                o.order_number AS OrderNumber,
                o.customer_id AS CustomerId,
                o.customer_name AS CustomerName,
                o.customer_email AS CustomerEmail,
                o.shipping_street AS ShippingStreet,
                o.shipping_city AS ShippingCity,
                o.shipping_country AS ShippingCountry,
                o.shipping_postal_code AS ShippingPostalCode,
                o.currency AS Currency,
                o.total_amount AS TotalAmount,
                o.status AS Status,
                o.carrier AS Carrier,
                o.tracking_code AS TrackingCode,
                o.rejection_reason AS RejectionReason,
                o.cancellation_reason AS CancellationReason,
                o.created_at_utc AS CreatedAtUtc,
                o.updated_at_utc AS UpdatedAtUtc
            FROM orders.orders o
            WHERE (@CustomerId IS NULL OR o.customer_id = @CustomerId)
              AND (@Status IS NULL OR o.status = @Status)
            ORDER BY o.created_at_utc DESC
            LIMIT @PageSize OFFSET @Offset;
            """;

        await using SqlMapper.GridReader multi = await connection.QueryMultipleAsync(
            sql,
            new
            {
                query.CustomerId,
                Status = string.IsNullOrWhiteSpace(query.Status) ? null : query.Status.Trim(),
                PageSize = pageSize,
                Offset = offset
            });

        int totalCount = await multi.ReadSingleAsync<int>();
        GetOrderByIdQueryHandler.OrderHeadRow[] heads =
            (await multi.ReadAsync<GetOrderByIdQueryHandler.OrderHeadRow>()).ToArray();

        if (heads.Length == 0)
        {
            return new PagedList<OrderResponse>([], page, pageSize, totalCount);
        }

        Guid[] orderIds = heads.Select(h => h.Id).ToArray();
        const string itemsSql =
            """
            SELECT
                oi.order_id AS OrderId,
                oi.id AS Id,
                oi.product_id AS ProductId,
                oi.sku AS Sku,
                oi.product_name AS ProductName,
                oi.quantity AS Quantity,
                oi.unit_price AS UnitPrice,
                oi.line_total AS LineTotal
            FROM orders.order_items oi
            WHERE oi.order_id = ANY(@OrderIds)
            ORDER BY oi.sku ASC
            """;

        IEnumerable<OrderItemWithParentRow> itemRows =
            await connection.QueryAsync<OrderItemWithParentRow>(itemsSql, new { OrderIds = orderIds });

        ILookup<Guid, OrderItemResponse> itemsByOrder = itemRows.ToLookup(
            r => r.OrderId,
            r => new OrderItemResponse(r.Id, r.ProductId, r.Sku, r.ProductName, r.Quantity, r.UnitPrice, r.LineTotal));

        OrderResponse[] responses = heads
            .Select(h => h.ToResponse(itemsByOrder[h.Id].ToArray()))
            .ToArray();

        return new PagedList<OrderResponse>(responses, page, pageSize, totalCount);
    }

    private sealed class OrderItemWithParentRow
    {
        public Guid OrderId { get; init; }
        public Guid Id { get; init; }
        public Guid ProductId { get; init; }
        public string Sku { get; init; } = string.Empty;
        public string ProductName { get; init; } = string.Empty;
        public int Quantity { get; init; }
        public decimal UnitPrice { get; init; }
        public decimal LineTotal { get; init; }
    }
}

public sealed record GetOrdersOverviewQuery : IQuery<OrdersOverviewResponse>;

internal sealed class GetOrdersOverviewQueryHandler(IDbConnectionFactory dbConnectionFactory)
    : IQueryHandler<GetOrdersOverviewQuery, OrdersOverviewResponse>
{
    public async Task<Result<OrdersOverviewResponse>> Handle(
        GetOrdersOverviewQuery query,
        CancellationToken cancellationToken = default)
    {
        await using DbConnection connection = await dbConnectionFactory.OpenConnectionAsync(cancellationToken);

        const string sql =
            """
            SELECT
                COUNT(*)::int AS TotalOrders,
                COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS PendingStockCount,
                COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS ConfirmedCount,
                COUNT(*) FILTER (WHERE status = 'Shipped')::int AS ShippedCount,
                COUNT(*) FILTER (WHERE status = 'Delivered')::int AS DeliveredCount,
                COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int AS RejectedOrCancelledCount,
                COALESCE(SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')), 0) AS ConfirmedRevenue
            FROM orders.orders
            """;

        OrdersOverviewResponse summary = await connection.QuerySingleAsync<OrdersOverviewResponse>(sql);
        return summary;
    }
}
