namespace ModularMonolith.Modules.Orders.Domain.Orders;

public enum OrderStatus
{
    PendingStock = 0,
    Confirmed = 1,
    Shipped = 2,
    Delivered = 3,
    StockRejected = 4,
    Cancelled = 5,

    /// <summary>The customer asked to cancel; Shipments has not yet confirmed that fulfilment had not started.</summary>
    CancellationPending = 6
}
