package io.modularmonolith.modules.shipments.domain.shipments;

import io.modularmonolith.common.domain.Entity;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Shipments' decision on an order's cancellation. Shipments is the single decision point: Orders hears about picking
 * asynchronously, so only Shipments can tell whether the warehouse has started on the order.
 */
public final class OrderCancellation extends Entity {
    private final UUID orderId;

    private OrderCancellation(UUID orderId) {
        this.orderId = orderId;
    }

    /**
     * Accepts the cancellation when the order has no shipment yet or its shipment is still Pending (which is then
     * cancelled), and refuses it (empty) once the warehouse has started picking.
     */
    public static Optional<OrderCancellation> decide(
            UUID orderId, String orderNumber, Optional<Shipment> shipment, Instant utcNow) {
        if (shipment.isPresent() && shipment.get().cancelBeforeFulfilment(utcNow).isFailure()) {
            return Optional.empty();
        }
        OrderCancellation cancellation = new OrderCancellation(orderId);
        cancellation.raise(new OrderCancellationAcceptedDomainEvent(orderId, orderNumber, utcNow));
        return Optional.of(cancellation);
    }

    public UUID orderId() {
        return orderId;
    }
}
