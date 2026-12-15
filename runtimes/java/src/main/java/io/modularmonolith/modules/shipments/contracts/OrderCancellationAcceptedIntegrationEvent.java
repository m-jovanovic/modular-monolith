package io.modularmonolith.modules.shipments.contracts;

import io.modularmonolith.common.eventbus.IIntegrationEvent;
import java.time.Instant;
import java.util.UUID;

/**
 * Tells Orders and Inventory that Shipments accepted an order's cancellation: no shipment for the order was or will
 * be picked, so the order is cancelled and its reserved stock can be released.
 */
public record OrderCancellationAcceptedIntegrationEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID orderId,
        String orderNumber) implements IIntegrationEvent {
}
