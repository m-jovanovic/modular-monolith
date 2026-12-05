package io.modularmonolith.modules.inventory.domain.stock;

import io.modularmonolith.common.domain.IDomainEvent;
import java.time.Instant;
import java.util.UUID;

public record LowStockDetectedDomainEvent(
        UUID id,
        Instant occurredOnUtc,
        UUID productId,
        String sku,
        String productName,
        int availableQuantity,
        int reorderThreshold) implements IDomainEvent {

    public LowStockDetectedDomainEvent(
            UUID productId,
            String sku,
            String productName,
            int availableQuantity,
            int reorderThreshold,
            Instant occurredOnUtc) {
        this(UUID.randomUUID(), occurredOnUtc, productId, sku, productName, availableQuantity, reorderThreshold);
    }
}
