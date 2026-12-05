package io.modularmonolith.modules.catalog.domain.products;

import io.modularmonolith.common.domain.IDomainEvent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record ProductPublishedDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID productId,
        String sku,
        String name,
        BigDecimal unitPrice,
        String currency,
        int initialStockQuantity,
        int reorderThreshold) implements IDomainEvent {

    public ProductPublishedDomainEvent(
            UUID productId,
            String sku,
            String name,
            BigDecimal unitPrice,
            String currency,
            int initialStockQuantity,
            int reorderThreshold,
            Instant occurredOnUtc) {
        this(UUID.randomUUID(), occurredOnUtc, productId, sku, name, unitPrice, currency, initialStockQuantity, reorderThreshold);
    }
}
