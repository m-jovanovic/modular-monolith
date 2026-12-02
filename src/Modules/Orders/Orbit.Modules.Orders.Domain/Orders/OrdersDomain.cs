using Orbit.Common.Domain;

namespace Orbit.Modules.Orders.Domain.Orders;

public enum OrderStatus
{
    PendingStock = 0,
    Confirmed = 1,
    Shipped = 2,
    Delivered = 3,
    StockRejected = 4,
    Cancelled = 5
}

public sealed record OrderLineSnapshot(
    Guid ProductId,
    string Sku,
    string ProductName,
    int Quantity,
    decimal UnitPrice);

public sealed record OrderPlacedDomainEvent(
    Guid OrderId,
    string OrderNumber,
    Guid CustomerId,
    string CustomerName,
    string CustomerEmail,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<OrderLineSnapshot> Items) : DomainEvent;

public sealed record OrderCancelledDomainEvent(
    Guid OrderId,
    string OrderNumber,
    string Reason) : DomainEvent;

public static class OrderErrors
{
    public static Error NotFound(Guid orderId) =>
        Error.NotFound("Orders.NotFound", $"Order '{orderId}' was not found.");

    public static Error CustomerNotFound(Guid customerId) =>
        Error.NotFound("Orders.CustomerNotFound", $"Customer '{customerId}' has not been registered in Orders.");

    public static Error ProductUnavailable(Guid productId) =>
        Error.Problem("Orders.ProductUnavailable", $"Product '{productId}' is not active in the catalog.");

    public static readonly Error EmptyOrder =
        Error.Problem("Orders.EmptyItems", "An order must contain at least one line item.");

    public static readonly Error MixedCurrenciesNotSupported =
        Error.Problem("Orders.MixedCurrencies", "All items in an order must share the same currency.");

    public static Error CannotCancelInStatus(OrderStatus status) =>
        Error.Conflict("Orders.CannotCancel", $"Order in status '{status}' cannot be cancelled.");
}

public sealed class Customer : Entity
{
    private Customer()
    {
        Email = string.Empty;
        FirstName = string.Empty;
        LastName = string.Empty;
    }

    public Guid Id { get; private set; }

    public string Email { get; private set; }

    public string FirstName { get; private set; }

    public string LastName { get; private set; }

    public string FullName => $"{FirstName} {LastName}".Trim();

    public DateTime CreatedAtUtc { get; private set; }

    public static Customer Create(Guid id, string email, string firstName, string lastName, DateTime createdAtUtc) =>
        new()
        {
            Id = id,
            Email = email.Trim().ToLowerInvariant(),
            FirstName = firstName.Trim(),
            LastName = lastName.Trim(),
            CreatedAtUtc = createdAtUtc
        };

    public void UpdateName(string firstName, string lastName)
    {
        FirstName = firstName.Trim();
        LastName = lastName.Trim();
    }
}

public sealed class OrderItem : Entity
{
    private OrderItem()
    {
        Sku = string.Empty;
        ProductName = string.Empty;
    }

    public Guid Id { get; private set; }

    public Guid OrderId { get; private set; }

    public Guid ProductId { get; private set; }

    public string Sku { get; private set; }

    public string ProductName { get; private set; }

    public int Quantity { get; private set; }

    public decimal UnitPrice { get; private set; }

    public decimal LineTotal { get; private set; }

    internal static OrderItem Create(
        Guid orderId,
        Guid productId,
        string sku,
        string productName,
        int quantity,
        decimal unitPrice) =>
        new()
        {
            Id = Guid.NewGuid(),
            OrderId = orderId,
            ProductId = productId,
            Sku = sku,
            ProductName = productName,
            Quantity = quantity,
            UnitPrice = unitPrice,
            LineTotal = decimal.Round(unitPrice * quantity, 2)
        };
}

public sealed class Order : Entity
{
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
        DateTime utcNow)
    {
        if (lineSnapshots.Count == 0)
        {
            return Result.Failure<Order>(OrderErrors.EmptyOrder);
        }

        Guid orderId = Guid.NewGuid();
        string shortToken = orderId.ToString("N")[..8].ToUpperInvariant();
        string orderNumber = $"ORB-{utcNow:yyyyMMdd}-{shortToken}";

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

            order._items.Add(item);
            total += item.LineTotal;
        }

        order.TotalAmount = decimal.Round(total, 2);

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
            lineSnapshots));

        return order;
    }

    public void ConfirmStock(DateTime utcNow)
    {
        if (Status != OrderStatus.PendingStock)
        {
            return;
        }

        Status = OrderStatus.Confirmed;
        UpdatedAtUtc = utcNow;
    }

    public void RejectNoStock(string reason, DateTime utcNow)
    {
        if (Status != OrderStatus.PendingStock)
        {
            return;
        }

        Status = OrderStatus.StockRejected;
        RejectionReason = reason;
        UpdatedAtUtc = utcNow;
    }

    public Result Cancel(string reason, DateTime utcNow)
    {
        if (Status is not (OrderStatus.PendingStock or OrderStatus.Confirmed))
        {
            return Result.Failure(OrderErrors.CannotCancelInStatus(Status));
        }

        string cleanReason = string.IsNullOrWhiteSpace(reason) ? "Customer requested cancellation" : reason.Trim();
        Status = OrderStatus.Cancelled;
        CancellationReason = cleanReason;
        UpdatedAtUtc = utcNow;

        Raise(new OrderCancelledDomainEvent(Id, OrderNumber, cleanReason));
        return Result.Success();
    }

    public void MarkShipped(string carrier, string trackingCode, DateTime utcNow)
    {
        if (Status is OrderStatus.Cancelled or OrderStatus.StockRejected or OrderStatus.Delivered)
        {
            return;
        }

        Status = OrderStatus.Shipped;
        Carrier = carrier;
        TrackingCode = trackingCode;
        UpdatedAtUtc = utcNow;
    }

    public void MarkDelivered(DateTime utcNow)
    {
        if (Status is not (OrderStatus.Shipped or OrderStatus.Confirmed))
        {
            return;
        }

        Status = OrderStatus.Delivered;
        UpdatedAtUtc = utcNow;
    }
}

public interface ICustomerRepository
{
    Task<Customer?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default);

    void Insert(Customer customer);
}

public interface IOrderRepository
{
    Task<Order?> GetByIdAsync(Guid id, CancellationToken cancellationToken = default);

    void Insert(Order order);
}

public interface IOrdersUnitOfWork
{
    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}
