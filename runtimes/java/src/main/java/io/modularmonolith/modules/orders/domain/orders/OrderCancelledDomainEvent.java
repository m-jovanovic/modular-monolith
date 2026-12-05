package io.modularmonolith.modules.orders.domain.orders;

import io.modularmonolith.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.UUID;

public record OrderCancelledDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID orderId,
        String orderNumber,
        String reason) implements IDomainEvent {

    public OrderCancelledDomainEvent(UUID orderId, String orderNumber, String reason, Instant occurredOnUtc) {
        this(UUID.randomUUID(), occurredOnUtc, orderId, orderNumber, reason);
    }
}
