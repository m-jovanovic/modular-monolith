using ModularMonolith.Common.Domain;

namespace ModularMonolith.Modules.Inventory.Domain.Reservations;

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
        DateTime utcNow,
        Guid? customerId = null)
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
            items,
            customerId));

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
