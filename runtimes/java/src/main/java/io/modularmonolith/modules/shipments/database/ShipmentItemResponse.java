package io.modularmonolith.modules.shipments.database;

import java.util.UUID;

public record ShipmentItemResponse(
        UUID id,
        UUID productId,
        String sku,
        String productName,
        int quantity) {
}
