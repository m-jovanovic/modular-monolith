package io.orbit.modules.inventory.application.reservations.reserveorderstock;

import java.util.UUID;

public record ReserveOrderStockLine(UUID productId, String sku, String productName, int quantity) {
}
