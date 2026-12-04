package io.orbit.modules.inventory.domain.purchaseorders;

import java.util.Optional;
import java.util.UUID;

public interface IPurchaseOrderRepository {
    Optional<PurchaseOrder> lock(UUID id);
    void insert(PurchaseOrder order);
    void update(PurchaseOrder order);
    Optional<Integer> receiptQuantity(UUID orderId, String reference);
    void recordReceipt(UUID orderId, String reference, int quantity);
}
