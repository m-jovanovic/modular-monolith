package io.orbit.modules.inventory.presentation.purchaseorders;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class CancelPurchaseOrderEndpoint {
    private final InventoryApplicationFacade inventory;

    public CancelPurchaseOrderEndpoint(InventoryApplicationFacade inventory) {
        this.inventory = inventory;
    }

    @PostMapping("/api/inventory/purchase-orders/{id}/cancel")
    @RequirePermission("inventory:modify")
    public ResponseEntity<Object> cancel(@PathVariable UUID id) {
        return ApiResults.noContent(inventory.cancelPurchaseOrder(id));
    }
}
