using Orbit.Common.Domain;

namespace Orbit.Modules.Inventory.Domain.Stock;

public enum StockMovementType
{
    InitialStock = 0,
    Restock = 1,
    Adjustment = 2,
    Reserved = 3,
    Released = 4,
    Dispatched = 5
}

public enum ReservationStatus
{
    Reserved = 0,
    Committed = 1,
    Released = 2,
    Rejected = 3
}

public sealed record LowStockDetectedDomainEvent(
    Guid ProductId,
    string Sku,
    string ProductName,
    int AvailableQuantity,
    int ReorderThreshold) : DomainEvent;

public sealed record ReservedLineSnapshot(
    Guid ProductId,
    string Sku,
    string ProductName,
    int Quantity);

public sealed record OrderStockReservedDomainEvent(
    Guid OrderId,
    string OrderNumber,
    string RecipientName,
    string ShippingStreet,
    string ShippingCity,
    string ShippingCountry,
    string ShippingPostalCode,
    IReadOnlyCollection<ReservedLineSnapshot> ReservedItems) : DomainEvent;

public sealed record OrderStockRejectedDomainEvent(
    Guid OrderId,
    string OrderNumber,
    string Reason) : DomainEvent;

public static class InventoryErrors
{
    public static Error StockItemNotFound(Guid productId) =>
        Error.NotFound("Inventory.StockItemNotFound", $"Stock item for product '{productId}' was not found.");

    public static Error ReservationNotFound(Guid orderId) =>
        Error.NotFound("Inventory.ReservationNotFound", $"Stock reservation for order '{orderId}' was not found.");

    public static readonly Error InvalidQuantity =
        Error.Problem("Inventory.InvalidQuantity", "Stock quantity must be positive.");

    public static readonly Error DiscontinuedRestockForbidden =
        Error.Problem("Inventory.DiscontinuedProduct", "Cannot restock a discontinued product.");

    public static Error InsufficientStock(string sku, int requested, int available) =>
        Error.Conflict(
            "Inventory.InsufficientStock",
            $"Insufficient available stock for SKU '{sku}': requested {requested}, available {available}.");

    public static readonly Error NegativeOnHandResult =
        Error.Problem("Inventory.NegativeOnHand", "Stock adjustment cannot reduce available stock below zero.");
}

public sealed class StockMovement : Entity
{
    private StockMovement()
    {
        Sku = string.Empty;
        Reference = string.Empty;
    }

    public Guid Id { get; private set; }

    public Guid StockItemId { get; private set; }

    public Guid ProductId { get; private set; }

    public string Sku { get; private set; }

    public StockMovementType MovementType { get; private set; }

    public int QuantityDelta { get; private set; }

    public string Reference { get; private set; }

    public DateTime OccurredAtUtc { get; private set; }

    internal static StockMovement Create(
        Guid stockItemId,
        Guid productId,
        string sku,
        StockMovementType movementType,
        int quantityDelta,
        string reference,
        DateTime occurredAtUtc) =>
        new()
        {
            Id = Guid.NewGuid(),
            StockItemId = stockItemId,
            ProductId = productId,
            Sku = sku,
            MovementType = movementType,
            QuantityDelta = quantityDelta,
            Reference = reference,
            OccurredAtUtc = occurredAtUtc
        };
}

public sealed class StockItem : Entity
{
    private StockItem()
    {
        Sku = string.Empty;
        ProductName = string.Empty;
    }

    public Guid Id { get; private set; }

    public Guid ProductId { get; private set; }

    public string Sku { get; private set; }

    public string ProductName { get; private set; }

    public int QuantityOnHand { get; private set; }

    public int QuantityReserved { get; private set; }

    public int AvailableQuantity => QuantityOnHand - QuantityReserved;

    public int ReorderThreshold { get; private set; }

    public bool IsDiscontinued { get; private set; }

    public DateTime UpdatedAtUtc { get; private set; }

    public static (StockItem Item, StockMovement? InitialMovement) Provision(
        Guid productId,
        string sku,
        string productName,
        int initialQuantity,
        int reorderThreshold,
        DateTime utcNow)
    {
        int safeInitial = Math.Max(0, initialQuantity);
        StockItem item = new()
        {
            Id = Guid.NewGuid(),
            ProductId = productId,
            Sku = sku.Trim().ToUpperInvariant(),
            ProductName = productName.Trim(),
            QuantityOnHand = safeInitial,
            QuantityReserved = 0,
            ReorderThreshold = Math.Max(0, reorderThreshold),
            IsDiscontinued = false,
            UpdatedAtUtc = utcNow
        };

        StockMovement? movement = safeInitial > 0
            ? StockMovement.Create(
                item.Id,
                item.ProductId,
                item.Sku,
                StockMovementType.InitialStock,
                safeInitial,
                "Catalog publish provisioning",
                utcNow)
            : null;

        return (item, movement);
    }

    public Result<StockMovement> Restock(int quantity, string reference, DateTime utcNow)
    {
        if (IsDiscontinued)
        {
            return Result.Failure<StockMovement>(InventoryErrors.DiscontinuedRestockForbidden);
        }

        if (quantity <= 0)
        {
            return Result.Failure<StockMovement>(InventoryErrors.InvalidQuantity);
        }

        QuantityOnHand += quantity;
        UpdatedAtUtc = utcNow;

        return StockMovement.Create(
            Id,
            ProductId,
            Sku,
            StockMovementType.Restock,
            quantity,
            string.IsNullOrWhiteSpace(reference) ? "Manual warehouse restock" : reference.Trim(),
            utcNow);
    }

    public Result<StockMovement> Adjust(int quantityDelta, int? newReorderThreshold, string reason, DateTime utcNow)
    {
        int projectedOnHand = QuantityOnHand + quantityDelta;
        if (projectedOnHand < QuantityReserved)
        {
            return Result.Failure<StockMovement>(InventoryErrors.NegativeOnHandResult);
        }

        QuantityOnHand = projectedOnHand;
        if (newReorderThreshold.HasValue)
        {
            ReorderThreshold = Math.Max(0, newReorderThreshold.Value);
        }

        UpdatedAtUtc = utcNow;
        CheckLowStockThreshold();

        return StockMovement.Create(
            Id,
            ProductId,
            Sku,
            StockMovementType.Adjustment,
            quantityDelta,
            string.IsNullOrWhiteSpace(reason) ? "Inventory cycle count adjustment" : reason.Trim(),
            utcNow);
    }

    public Result<StockMovement> Reserve(int quantity, string orderNumber, DateTime utcNow)
    {
        if (quantity <= 0)
        {
            return Result.Failure<StockMovement>(InventoryErrors.InvalidQuantity);
        }

        if (AvailableQuantity < quantity)
        {
            return Result.Failure<StockMovement>(
                InventoryErrors.InsufficientStock(Sku, quantity, AvailableQuantity));
        }

        QuantityReserved += quantity;
        UpdatedAtUtc = utcNow;
        CheckLowStockThreshold();

        return StockMovement.Create(
            Id,
            ProductId,
            Sku,
            StockMovementType.Reserved,
            -quantity,
            $"Reserved for order {orderNumber}",
            utcNow);
    }

    public StockMovement ReleaseReservation(int quantity, string orderNumber, DateTime utcNow)
    {
        int released = Math.Min(QuantityReserved, Math.Max(0, quantity));
        QuantityReserved -= released;
        UpdatedAtUtc = utcNow;

        return StockMovement.Create(
            Id,
            ProductId,
            Sku,
            StockMovementType.Released,
            released,
            $"Released from cancelled order {orderNumber}",
            utcNow);
    }

    public StockMovement CommitDispatch(int quantity, string shipmentNumber, DateTime utcNow)
    {
        int committed = Math.Min(QuantityReserved, Math.Max(0, quantity));
        QuantityReserved -= committed;
        QuantityOnHand = Math.Max(0, QuantityOnHand - committed);
        UpdatedAtUtc = utcNow;

        return StockMovement.Create(
            Id,
            ProductId,
            Sku,
            StockMovementType.Dispatched,
            -committed,
            $"Dispatched in shipment {shipmentNumber}",
            utcNow);
    }

    public void MarkDiscontinued(DateTime utcNow)
    {
        IsDiscontinued = true;
        UpdatedAtUtc = utcNow;
    }

    private void CheckLowStockThreshold()
    {
        if (AvailableQuantity <= ReorderThreshold && !IsDiscontinued)
        {
            Raise(new LowStockDetectedDomainEvent(
                ProductId,
                Sku,
                ProductName,
                AvailableQuantity,
                ReorderThreshold));
        }
    }
}

public sealed class StockReservationLine : Entity
{
    private StockReservationLine()
    {
        Sku = string.Empty;
        ProductName = string.Empty;
    }

    public Guid Id { get; private set; }

    public Guid StockReservationId { get; private set; }

    public Guid ProductId { get; private set; }

    public string Sku { get; private set; }

    public string ProductName { get; private set; }

    public int Quantity { get; private set; }

    internal static StockReservationLine Create(
        Guid reservationId,
        Guid productId,
        string sku,
        string productName,
        int quantity) =>
        new()
        {
            Id = Guid.NewGuid(),
            StockReservationId = reservationId,
            ProductId = productId,
            Sku = sku,
            ProductName = productName,
            Quantity = quantity
        };
}

public sealed class StockReservation : Entity
{
    private readonly List<StockReservationLine> _lines = [];

    private StockReservation()
    {
        OrderNumber = string.Empty;
        RecipientName = string.Empty;
        ShippingStreet = string.Empty;
        ShippingCity = string.Empty;
        ShippingCountry = string.Empty;
        ShippingPostalCode = string.Empty;
    }

    public Guid Id { get; private set; }

    public Guid OrderId { get; private set; }

    public string OrderNumber { get; private set; }

    public string RecipientName { get; private set; }

    public string ShippingStreet { get; private set; }

    public string ShippingCity { get; private set; }

    public string ShippingCountry { get; private set; }

    public string ShippingPostalCode { get; private set; }

    public ReservationStatus Status { get; private set; }

    public string? RejectionReason { get; private set; }

    public DateTime CreatedAtUtc { get; private set; }

    public DateTime UpdatedAtUtc { get; private set; }

    public IReadOnlyCollection<StockReservationLine> Lines => _lines.AsReadOnly();

    public static StockReservation CreateReserved(
        Guid orderId,
        string orderNumber,
        string recipientName,
        string shippingStreet,
        string shippingCity,
        string shippingCountry,
        string shippingPostalCode,
        IReadOnlyCollection<ReservedLineSnapshot> items,
        DateTime utcNow)
    {
        Guid reservationId = Guid.NewGuid();
        StockReservation reservation = new()
        {
            Id = reservationId,
            OrderId = orderId,
            OrderNumber = orderNumber,
            RecipientName = recipientName,
            ShippingStreet = shippingStreet,
            ShippingCity = shippingCity,
            ShippingCountry = shippingCountry,
            ShippingPostalCode = shippingPostalCode,
            Status = ReservationStatus.Reserved,
            CreatedAtUtc = utcNow,
            UpdatedAtUtc = utcNow
        };

        foreach (ReservedLineSnapshot item in items)
        {
            reservation._lines.Add(StockReservationLine.Create(
                reservationId,
                item.ProductId,
                item.Sku,
                item.ProductName,
                item.Quantity));
        }

        reservation.Raise(new OrderStockReservedDomainEvent(
            orderId,
            orderNumber,
            recipientName,
            shippingStreet,
            shippingCity,
            shippingCountry,
            shippingPostalCode,
            items));

        return reservation;
    }

    public static StockReservation CreateRejected(
        Guid orderId,
        string orderNumber,
        string recipientName,
        string reason,
        DateTime utcNow)
    {
        StockReservation reservation = new()
        {
            Id = Guid.NewGuid(),
            OrderId = orderId,
            OrderNumber = orderNumber,
            RecipientName = recipientName,
            Status = ReservationStatus.Rejected,
            RejectionReason = reason,
            CreatedAtUtc = utcNow,
            UpdatedAtUtc = utcNow
        };

        reservation.Raise(new OrderStockRejectedDomainEvent(orderId, orderNumber, reason));
        return reservation;
    }

    public bool MarkReleased(DateTime utcNow)
    {
        if (Status != ReservationStatus.Reserved)
        {
            return false;
        }

        Status = ReservationStatus.Released;
        UpdatedAtUtc = utcNow;
        return true;
    }

    public bool MarkCommitted(DateTime utcNow)
    {
        if (Status != ReservationStatus.Reserved)
        {
            return false;
        }

        Status = ReservationStatus.Committed;
        UpdatedAtUtc = utcNow;
        return true;
    }
}

public interface IStockRepository
{
    Task<StockItem?> GetByProductIdAsync(Guid productId, CancellationToken cancellationToken = default);

    Task<IReadOnlyDictionary<Guid, StockItem>> GetByProductIdsForUpdateAsync(
        IReadOnlyCollection<Guid> productIds,
        CancellationToken cancellationToken = default);

    Task<StockReservation?> GetReservationByOrderIdAsync(Guid orderId, CancellationToken cancellationToken = default);

    void InsertStockItem(StockItem item);

    void InsertMovement(StockMovement movement);

    void InsertReservation(StockReservation reservation);
}

public interface IInventoryUnitOfWork
{
    Task<int> SaveChangesAsync(CancellationToken cancellationToken = default);
}
