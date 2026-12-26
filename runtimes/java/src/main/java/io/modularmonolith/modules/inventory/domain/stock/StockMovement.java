package io.modularmonolith.modules.inventory.domain.stock;

import io.modularmonolith.common.domain.Uuids;
import java.time.Instant;
import java.util.UUID;

public record StockMovement(
        UUID id,
        UUID stockItemId,
        UUID productId,
        String sku,
        StockMovementType movementType,
        int quantityDelta,
        String reference,
        Instant occurredAtUtc) {

    static StockMovement create(
            UUID stockItemId,
            UUID productId,
            String sku,
            StockMovementType movementType,
            int quantityDelta,
            String reference,
            Instant occurredAtUtc) {
        return new StockMovement(
                Uuids.newUuid(), stockItemId, productId, sku, movementType, quantityDelta, reference, occurredAtUtc);
    }
}
