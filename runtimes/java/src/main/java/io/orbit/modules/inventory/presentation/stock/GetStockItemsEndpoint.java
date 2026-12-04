package io.orbit.modules.inventory.presentation.stock;

import io.orbit.common.presentation.ApiResults;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class GetStockItemsEndpoint {
    private final InventoryApplicationFacade inventory;

    public GetStockItemsEndpoint(InventoryApplicationFacade inventory) {
        this.inventory = inventory;
    }

    @GetMapping("/api/inventory/stock")
    public ResponseEntity<Object> listWarehouseLevels(
            @RequestParam(name = "lowStockOnly", required = false) Boolean lowStockOnly) {
        return ApiResults.ok(inventory.getStockItems(Boolean.TRUE.equals(lowStockOnly)));
    }
}
