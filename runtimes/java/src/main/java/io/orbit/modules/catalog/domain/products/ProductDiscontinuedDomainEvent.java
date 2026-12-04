package io.orbit.modules.catalog.domain.products;

import io.orbit.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.UUID;

public record ProductDiscontinuedDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID productId,
        String sku) implements IDomainEvent {

    public ProductDiscontinuedDomainEvent(UUID productId, String sku, Instant occurredOnUtc) {
        this(UUID.randomUUID(), occurredOnUtc, productId, sku);
    }
}
