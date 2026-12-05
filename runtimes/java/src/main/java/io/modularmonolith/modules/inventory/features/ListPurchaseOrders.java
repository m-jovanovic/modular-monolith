package io.modularmonolith.modules.inventory.features;

import io.modularmonolith.common.presentation.RequirePermission;
import io.modularmonolith.modules.inventory.database.InventoryReadQueries;
import io.modularmonolith.modules.inventory.database.PurchaseOrderResponse;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The ListPurchaseOrders use case: its request types, handler, endpoint and event handlers. */
public final class ListPurchaseOrders {
    private ListPurchaseOrders() {
    }

    public static record ListPurchaseOrdersHandler(InventoryReadQueries queries) {
        public List<PurchaseOrderResponse> handle() {
            return queries.findPurchaseOrders();
        }
    }

    @RestController
    public static final class ListPurchaseOrdersEndpoint {
        private final ListPurchaseOrdersHandler listPurchaseOrders;

        public ListPurchaseOrdersEndpoint(ListPurchaseOrdersHandler listPurchaseOrders) {
            this.listPurchaseOrders = listPurchaseOrders;
        }

        @GetMapping("/api/inventory/purchase-orders")
        @RequirePermission("inventory:modify")
        public List<PurchaseOrderResponse> list() {
            return listPurchaseOrders.handle();
        }
    }
}
