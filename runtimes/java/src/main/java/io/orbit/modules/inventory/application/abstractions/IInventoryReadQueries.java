package io.orbit.modules.inventory.application.abstractions;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IInventoryReadQueries {
    List<PurchaseOrderResponse> findPurchaseOrders();

    List<StockItemRow> findStockItems(boolean lowStockOnly);

    Optional<StockItemRow> findStockByProductId(UUID productId);

    List<StockMovementRow> findMovements(UUID productId, int limit);
}
