package io.orbit.modules.inventory.application.abstractions;

import java.time.Instant;
import java.util.UUID;

public record StockMovementRow(
        UUID id,
        UUID productId,
        String sku,
        String movementType,
        int quantityDelta,
        String reference,
        Instant occurredAtUtc) {
}
