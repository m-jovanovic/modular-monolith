package io.orbit.modules.inventory.application.purchaseorders.receive;

import java.util.UUID;

public record ReceivePurchaseOrder(UUID orderId, int quantity, String receiptReference) {
}
