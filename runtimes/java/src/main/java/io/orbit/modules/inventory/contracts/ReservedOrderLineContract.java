package io.orbit.modules.inventory.contracts;

import java.util.UUID;

public record ReservedOrderLineContract(
        UUID productId,
        String sku,
        String productName,
        int quantity) {
}
