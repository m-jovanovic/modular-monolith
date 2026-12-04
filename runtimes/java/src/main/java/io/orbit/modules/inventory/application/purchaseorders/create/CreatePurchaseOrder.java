package io.orbit.modules.inventory.application.purchaseorders.create;

import java.util.UUID;

public record CreatePurchaseOrder(UUID productId, String supplier, int quantity) {
}
