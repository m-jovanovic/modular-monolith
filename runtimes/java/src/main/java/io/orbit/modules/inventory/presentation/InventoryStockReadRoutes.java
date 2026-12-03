package io.orbit.modules.inventory.presentation;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class InventoryStockReadRoutes {
    private final InventoryApplicationFacade inventory;

    public InventoryStockReadRoutes(InventoryApplicationFacade inventory) {
        this.inventory = inventory;
    }

    @GetMapping("/api/inventory/stock")
    public ResponseEntity<Object> listWarehouseLevels(
            @RequestParam(name = "lowStockOnly", required = false) Boolean lowStockOnly) {
        return ApiResults.ok(inventory.getStockItems(Boolean.TRUE.equals(lowStockOnly)));
    }

    @GetMapping("/api/inventory/stock/{productId}")
    public ResponseEntity<Object> fetchSkuLevel(@PathVariable("productId") UUID productId) {
        return ApiResults.ok(inventory.getStockByProduct(productId));
    }

    @GetMapping("/api/inventory/movements")
    @RequirePermission("inventory:read")
    public ResponseEntity<Object> listLedgerMovements(
            @RequestParam(name = "productId", required = false) UUID productId,
            @RequestParam(name = "limit", required = false) Integer limit) {
        return ApiResults.ok(inventory.getMovements(productId, limit != null ? limit : 50));
    }
}
