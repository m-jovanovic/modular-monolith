package io.orbit.modules.catalog.application.products.getproductbyid;

import io.orbit.modules.catalog.application.abstractions.ProductRow;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record ProductResponse(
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

    public static ProductResponse fromRow(ProductRow row) {
        return new ProductResponse(
                row.id(),
                row.categoryId(),
                row.categoryName(),
                row.sku(),
                row.name(),
                row.description(),
                row.unitPrice(),
                row.currency(),
                row.weightGrams(),
                row.initialStockQuantity(),
                row.reorderThreshold(),
                row.status(),
                row.createdAtUtc(),
                row.updatedAtUtc());
    }
}
