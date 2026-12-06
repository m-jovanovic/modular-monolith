package io.modularmonolith.modules.catalog.domain.products;

import io.modularmonolith.common.domain.IDomainEvent;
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
