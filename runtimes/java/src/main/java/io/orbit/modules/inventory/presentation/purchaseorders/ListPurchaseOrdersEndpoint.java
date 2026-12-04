package io.orbit.modules.inventory.presentation.purchaseorders;

import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import io.orbit.modules.inventory.application.purchaseorders.listorders.PurchaseOrderResponse;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class ListPurchaseOrdersEndpoint {
    private final InventoryApplicationFacade inventory;

    public ListPurchaseOrdersEndpoint(InventoryApplicationFacade inventory) {
        this.inventory = inventory;
    }

    @GetMapping("/api/inventory/purchase-orders")
    @RequirePermission("inventory:modify")
    public List<PurchaseOrderResponse> list() {
        return inventory.listPurchaseOrders();
    }
}
