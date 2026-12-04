package io.orbit.modules.inventory.application.stock.getstockitems;

import io.orbit.modules.inventory.application.abstractions.StockItemRow;
import java.time.Instant;
import java.util.UUID;

public record StockItemResponse(
        UUID id,
        UUID productId,
        String sku,
        String productName,
        int quantityOnHand,
        int quantityReserved,
        int availableQuantity,
        int reorderThreshold,
        boolean isLowStock,
        boolean isDiscontinued,
        Instant updatedAtUtc) {

    public static StockItemResponse fromRow(StockItemRow row) {
        return new StockItemResponse(
                row.id(),
                row.productId(),
                row.sku(),
                row.productName(),
                row.quantityOnHand(),
                row.quantityReserved(),
                row.availableQuantity(),
                row.reorderThreshold(),
                row.isLowStock(),
                row.isDiscontinued(),
                row.updatedAtUtc());
    }
}
