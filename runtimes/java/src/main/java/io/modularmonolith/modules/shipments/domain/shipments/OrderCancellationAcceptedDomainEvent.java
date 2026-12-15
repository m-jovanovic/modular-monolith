package io.modularmonolith.modules.shipments.domain.shipments;

import io.modularmonolith.common.domain.IDomainEvent;
import io.modularmonolith.common.domain.Uuids;
import java.time.Instant;
import java.util.UUID;

/** Raised when Shipments accepts an order's cancellation because the warehouse has not started on it. */
public record OrderCancellationAcceptedDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID orderId,
        String orderNumber) implements IDomainEvent {

    public OrderCancellationAcceptedDomainEvent(UUID orderId, String orderNumber, Instant occurredOnUtc) {
        this(Uuids.newUuid(), occurredOnUtc, orderId, orderNumber);
    }
}
