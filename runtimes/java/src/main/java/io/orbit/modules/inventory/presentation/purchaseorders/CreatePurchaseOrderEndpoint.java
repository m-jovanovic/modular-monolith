package io.orbit.modules.inventory.presentation.purchaseorders;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import io.orbit.modules.inventory.application.purchaseorders.create.CreatePurchaseOrder;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import tools.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class CreatePurchaseOrderEndpoint {
    private final InventoryApplicationFacade inventory;

    public CreatePurchaseOrderEndpoint(InventoryApplicationFacade inventory) {
        this.inventory = inventory;
    }

    public record CreateBody(UUID productId, JsonNode supplier, JsonNode quantity) {
    }

    @PostMapping("/api/inventory/purchase-orders")
    @RequirePermission("inventory:modify")
    public ResponseEntity<Object> create(@RequestBody CreateBody body) {
        return inventory.createPurchaseOrder(new CreatePurchaseOrder(
                        body.productId(), PurchaseOrderPayload.text(body.supplier()), PurchaseOrderPayload.quantity(body.quantity())))
                .match(id -> ResponseEntity.status(201).body(Map.of("purchaseOrderId", id)), ApiResults::problem);
    }
}
