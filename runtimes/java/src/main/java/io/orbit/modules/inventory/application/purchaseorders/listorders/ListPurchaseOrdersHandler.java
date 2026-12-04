package io.orbit.modules.inventory.application.purchaseorders.listorders;

import io.orbit.modules.inventory.application.abstractions.IInventoryReadQueries;
import io.orbit.modules.inventory.application.abstractions.PurchaseOrderResponse;
import java.util.List;

public record ListPurchaseOrdersHandler(IInventoryReadQueries queries) {
    public List<PurchaseOrderResponse> handle() {
        return queries.findPurchaseOrders();
    }
}
