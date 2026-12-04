package io.orbit.modules.shipments.application.abstractions;

import java.util.UUID;

public record ShipmentItemRow(
        UUID id,
        UUID productId,
        String sku,
        String productName,
        int quantity) {
}
