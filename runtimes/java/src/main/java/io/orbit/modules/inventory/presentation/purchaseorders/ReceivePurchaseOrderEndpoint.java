package io.orbit.modules.inventory.presentation.purchaseorders;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import io.orbit.modules.inventory.application.purchaseorders.receive.ReceivePurchaseOrder;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import tools.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class ReceivePurchaseOrderEndpoint {
    private final InventoryApplicationFacade inventory;

    public ReceivePurchaseOrderEndpoint(InventoryApplicationFacade inventory) {
        this.inventory = inventory;
    }

    public record ReceiptBody(JsonNode quantity, JsonNode receiptReference) {
    }

    @PostMapping("/api/inventory/purchase-orders/{id}/receive")
    @RequirePermission("inventory:modify")
    public ResponseEntity<Object> receive(@PathVariable UUID id, @RequestBody ReceiptBody body) {
        return ApiResults.noContent(inventory.receivePurchaseOrder(new ReceivePurchaseOrder(
                id, PurchaseOrderPayload.quantity(body.quantity()), PurchaseOrderPayload.text(body.receiptReference()))));
    }
}
