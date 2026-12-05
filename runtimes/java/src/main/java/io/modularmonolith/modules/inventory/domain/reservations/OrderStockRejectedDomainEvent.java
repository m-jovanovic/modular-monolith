package io.modularmonolith.modules.inventory.domain.reservations;

import io.modularmonolith.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.UUID;

public record OrderStockRejectedDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID orderId,
        String orderNumber,
        String reason) implements IDomainEvent {

    public OrderStockRejectedDomainEvent(UUID orderId, String orderNumber, String reason, Instant occurredOnUtc) {
        this(UUID.randomUUID(), occurredOnUtc, orderId, orderNumber, reason);
    }
}
