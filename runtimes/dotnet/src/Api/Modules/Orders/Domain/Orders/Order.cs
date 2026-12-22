using ModularMonolith.Common.Domain;

namespace ModularMonolith.Modules.Orders.Domain.Orders;

public sealed class Order : Entity
{
    /// <summary>The largest amount the money columns of <c>orders.orders</c> and <c>orders.order_items</c> (<c>numeric(18,2)</c>) hold.</summary>
    public const decimal MaxAmount = 9_999_999_999_999_999.99m;

    private readonly List<OrderItem> _items = [];

    private Order()
    {
        OrderNumber = string.Empty;
        CustomerName = string.Empty;
        CustomerEmail = string.Empty;
        ShippingStreet = string.Empty;
        ShippingCity = string.Empty;
        ShippingCountry = string.Empty;
        ShippingPostalCode = string.Empty;
        Currency = "USD";
    }

    public Guid Id { get; private set; }

    public string OrderNumber { get; private set; }

    public Guid CustomerId { get; private set; }

    public string CustomerName { get; private set; }

    public string CustomerEmail { get; private set; }

    public string ShippingStreet { get; private set; }

    public string ShippingCity { get; private set; }

    public string ShippingCountry { get; private set; }

    public string ShippingPostalCode { get; private set; }

    public string Currency { get; private set; }

    public decimal TotalAmount { get; private set; }

    public OrderStatus Status { get; private set; }

    public string? Carrier { get; private set; }

    public string? TrackingCode { get; private set; }

    public string? RejectionReason { get; private set; }

    public string? CancellationReason { get; private set; }

    /// <summary>Set by a client's Idempotency-Key, so a retried request returns the order it already placed.</summary>
    public string? IdempotencyKey { get; private set; }

    /// <summary>When the warehouse started picking; from then on the order can no longer be cancelled.</summary>
    public DateTime? FulfilmentStartedAtUtc { get; private set; }

    public DateTime CreatedAtUtc { get; private set; }

    public DateTime UpdatedAtUtc { get; private set; }

    public IReadOnlyCollection<OrderItem> Items => _items.AsReadOnly();

    public static Result<Order> Create(
        Guid customerId,
        string customerName,
        string customerEmail,
        string shippingStreet,
        string shippingCity,
        string shippingCountry,
        string shippingPostalCode,
        string currency,
        IReadOnlyCollection<OrderLineSnapshot> lineSnapshots,
        DateTime utcNow,
        string? recipientName = null,
        string? idempotencyKey = null)
    {
        if (lineSnapshots.Count == 0)
        {
            return Result.Failure<Order>(OrderErrors.EmptyOrder);
        }

        Guid orderId = Guid.CreateVersion7();
        // The last 12 hex digits are random in a UUIDv7 (the leading ones encode the timestamp).
        string shortToken = orderId.ToString("N")[^12..].ToUpperInvariant();
        string orderNumber = $"ORD-{utcNow:yyyyMMdd}-{shortToken}";

        Order order = new()
        {
            Id = orderId,
            OrderNumber = orderNumber,
            CustomerId = customerId,
            CustomerName = customerName.Trim(),
            CustomerEmail = customerEmail.Trim().ToLowerInvariant(),
            ShippingStreet = shippingStreet.Trim(),
            ShippingCity = shippingCity.Trim(),
            ShippingCountry = shippingCountry.Trim(),
            ShippingPostalCode = shippingPostalCode.Trim(),
            Currency = currency.Trim().ToUpperInvariant(),
            Status = OrderStatus.PendingStock,
            IdempotencyKey = idempotencyKey,
            CreatedAtUtc = utcNow,
            UpdatedAtUtc = utcNow
        };

        decimal total = 0m;
        foreach (OrderLineSnapshot line in lineSnapshots)
        {
            OrderItem item = OrderItem.Create(
                orderId,
                line.ProductId,
                line.Sku,
                line.ProductName,
                line.Quantity,
                line.UnitPrice);

            if (item.LineTotal > MaxAmount)
            {
                return Result.Failure<Order>(OrderErrors.AmountTooLarge);
            }

            order._items.Add(item);
            total += item.LineTotal;
        }

        order.TotalAmount = decimal.Round(total, 2);
        if (order.TotalAmount > MaxAmount)
        {
            return Result.Failure<Order>(OrderErrors.AmountTooLarge);
        }

        order.Raise(new OrderPlacedDomainEvent(
            order.Id,
            order.OrderNumber,
            order.CustomerId,
            order.CustomerName,
            order.CustomerEmail,
            order.ShippingStreet,
            order.ShippingCity,
            order.ShippingCountry,
            order.ShippingPostalCode,
            lineSnapshots,
            string.IsNullOrWhiteSpace(recipientName) ? order.CustomerName : recipientName.Trim()));

        return order;
    }

    public bool ConfirmStock(DateTime utcNow)
    {
        if (Status != OrderStatus.PendingStock)
        {
            return false;
        }

        Status = OrderStatus.Confirmed;
        UpdatedAtUtc = utcNow;
        return true;
    }

    public bool RejectNoStock(string reason, DateTime utcNow)
    {
        if (Status != OrderStatus.PendingStock)
        {
            return false;
        }

        Status = OrderStatus.StockRejected;
        RejectionReason = reason;
        UpdatedAtUtc = utcNow;
        return true;
    }

    /// <summary>
    /// Asks for the order to be cancelled. The order only becomes <see cref="OrderStatus.Cancelled"/> once Shipments
    /// accepts the cancellation (<see cref="ConfirmCancellation"/>): this module hears about picking asynchronously,
    /// so only Shipments can tell for certain that the warehouse has not started on the order.
    /// </summary>
    public Result Cancel(string reason, DateTime utcNow)
    {
        if (Status == OrderStatus.CancellationPending)
        {
            return Result.Success();
        }

        if (Status is not (OrderStatus.PendingStock or OrderStatus.Confirmed))
        {
            return Result.Failure(OrderErrors.CannotCancelInStatus(Status));
        }

        if (FulfilmentStartedAtUtc is not null)
        {
            return Result.Failure(OrderErrors.FulfilmentStarted);
        }

        string cleanReason = string.IsNullOrWhiteSpace(reason) ? "Customer requested cancellation" : reason.Trim();
        Status = OrderStatus.CancellationPending;
        CancellationReason = cleanReason;
        UpdatedAtUtc = utcNow;

        Raise(new OrderCancelledDomainEvent(Id, OrderNumber, cleanReason));
        return Result.Success();
    }

    /// <summary>Shipments accepted the cancellation: no shipment for this order will ever be picked.</summary>
    public bool ConfirmCancellation(DateTime utcNow)
    {
        if (Status != OrderStatus.CancellationPending)
        {
            return false;
        }

        Status = OrderStatus.Cancelled;
        UpdatedAtUtc = utcNow;
        return true;
    }

    public bool MarkFulfilmentStarted(DateTime utcNow)
    {
        // A shipment exists only after stock was reserved, so picking can start before this module has handled
        // order-stock-reserved: PendingStock is accepted too, and the order stops being cancellable. A pending
        // cancellation lost the race with the warehouse, so Shipments refused it and the order goes on as Confirmed.
        if (Status is not (OrderStatus.PendingStock or OrderStatus.Confirmed or OrderStatus.CancellationPending)
            || FulfilmentStartedAtUtc is not null)
        {
            return false;
        }

        if (Status == OrderStatus.CancellationPending)
        {
            Status = OrderStatus.Confirmed;
            CancellationReason = null;
        }

        FulfilmentStartedAtUtc = utcNow;
        UpdatedAtUtc = utcNow;
        return true;
    }

    public bool MarkShipped(string carrier, string trackingCode, DateTime utcNow)
    {
        if (Status is OrderStatus.Cancelled or OrderStatus.StockRejected or OrderStatus.Shipped)
        {
            return false;
        }

        if (Status == OrderStatus.Delivered)
        {
            // shipment-delivered can be handled before shipment-dispatched: the order stays Delivered and only
            // takes the carrier and tracking code it never got. A redelivered dispatch changes nothing.
            if (Carrier is null)
            {
                Carrier = carrier;
                TrackingCode = trackingCode;
                UpdatedAtUtc = utcNow;
                return true;
            }

            return false;
        }

        // A dispatch while a cancellation is pending means Shipments refused it: the goods left the warehouse.
        Status = OrderStatus.Shipped;
        CancellationReason = null;
        Carrier = carrier;
        TrackingCode = trackingCode;
        UpdatedAtUtc = utcNow;
        return true;
    }

    public bool MarkDelivered(DateTime utcNow)
    {
        // A delivered shipment implies reserved stock, so PendingStock (order-stock-reserved not handled yet) is
        // accepted like Confirmed (shipment-dispatched not handled yet).
        if (Status is not (OrderStatus.PendingStock or OrderStatus.Confirmed or OrderStatus.Shipped
            or OrderStatus.CancellationPending))
        {
            return false;
        }

        Status = OrderStatus.Delivered;
        CancellationReason = null;
        UpdatedAtUtc = utcNow;
        return true;
    }
}
