using ModularMonolith.Common.Domain;

namespace ModularMonolith.Modules.Shipments.Domain.Shipments;

/// <summary>
/// The warehouse's answer to an order's cancellation, stored as the <c>cancelled_orders</c> tombstone. Shipments is
/// the single place that decides between a cancellation and the start of fulfilment: it accepts a cancellation only
/// while the order's shipment is still pending (or not created yet), and refuses it once picking has started.
/// </summary>
public sealed class OrderCancellation : Entity
{
    private OrderCancellation()
    {
    }

    public Guid OrderId { get; private set; }

    /// <summary>
    /// Decides the cancellation of <paramref name="orderId"/>. Returns <c>null</c> when it is refused because the
    /// shipment has already left <see cref="ShipmentStatus.Pending"/>; otherwise the shipment, if any, is cancelled.
    /// </summary>
    public static OrderCancellation? Decide(Guid orderId, string orderNumber, Shipment? shipment, DateTime utcNow)
    {
        if (shipment is not null && shipment.CancelBeforeFulfilment(utcNow).IsFailure)
        {
            return null;
        }

        OrderCancellation cancellation = new() { OrderId = orderId };
        cancellation.Raise(new OrderCancellationAcceptedDomainEvent(orderId, orderNumber));
        return cancellation;
    }
}
