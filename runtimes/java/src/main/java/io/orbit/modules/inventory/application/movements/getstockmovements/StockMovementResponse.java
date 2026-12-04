package io.orbit.modules.inventory.application.movements.getstockmovements;

import io.orbit.modules.inventory.application.abstractions.StockMovementRow;
import java.time.Instant;
import java.util.UUID;

public record StockMovementResponse(
        UUID id,
        UUID productId,
        String sku,
        String movementType,
        int quantityDelta,
        String reference,
        Instant occurredAtUtc) {

    public static StockMovementResponse fromRow(StockMovementRow row) {
        return new StockMovementResponse(
                row.id(),
                row.productId(),
                row.sku(),
                row.movementType(),
                row.quantityDelta(),
                row.reference(),
                row.occurredAtUtc());
    }
}
