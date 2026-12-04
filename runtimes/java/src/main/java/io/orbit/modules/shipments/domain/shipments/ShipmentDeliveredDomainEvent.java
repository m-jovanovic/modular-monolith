package io.orbit.modules.shipments.domain.shipments;

import io.orbit.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.UUID;

public record ShipmentDeliveredDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID shipmentId,
        String shipmentNumber,
        UUID orderId,
        Instant deliveredAtUtc) implements IDomainEvent {

    public ShipmentDeliveredDomainEvent(
            UUID shipmentId,
            String shipmentNumber,
            UUID orderId,
            Instant deliveredAtUtc) {
        this(UUID.randomUUID(), deliveredAtUtc, shipmentId, shipmentNumber, orderId, deliveredAtUtc);
    }
}
