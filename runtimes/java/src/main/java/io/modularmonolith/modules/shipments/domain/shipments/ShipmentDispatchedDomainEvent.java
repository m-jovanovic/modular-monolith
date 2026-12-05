package io.modularmonolith.modules.shipments.domain.shipments;

import io.modularmonolith.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.UUID;

public record ShipmentDispatchedDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID shipmentId,
        String shipmentNumber,
        UUID orderId,
        String carrier,
        String trackingCode) implements IDomainEvent {

    public ShipmentDispatchedDomainEvent(
            UUID shipmentId,
            String shipmentNumber,
            UUID orderId,
            String carrier,
            String trackingCode,
            Instant occurredOnUtc) {
        this(UUID.randomUUID(), occurredOnUtc, shipmentId, shipmentNumber, orderId, carrier, trackingCode);
    }
}
