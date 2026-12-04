package io.orbit.modules.catalog.application.abstractions;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record ProductRow(
        UUID id,
        UUID categoryId,
        String categoryName,
        String sku,
        String name,
        String description,
        BigDecimal unitPrice,
        String currency,
        int weightGrams,
        int initialStockQuantity,
        int reorderThreshold,
        String status,
        Instant createdAtUtc,
        Instant updatedAtUtc) {
}
