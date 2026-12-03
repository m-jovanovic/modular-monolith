package io.orbit.modules.inventory.integrationevents;

import java.util.UUID;

public record ReservedOrderLineContract(
        UUID productId,
        String sku,
        String productName,
        int quantity) {
}
