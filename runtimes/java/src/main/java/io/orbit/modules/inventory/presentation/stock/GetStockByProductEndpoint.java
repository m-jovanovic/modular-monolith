package io.orbit.modules.inventory.presentation.stock;

import io.orbit.common.presentation.ApiResults;
import io.orbit.modules.inventory.application.InventoryApplicationFacade;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class GetStockByProductEndpoint {
    private final InventoryApplicationFacade inventory;

    public GetStockByProductEndpoint(InventoryApplicationFacade inventory) {
        this.inventory = inventory;
    }

    @GetMapping("/api/inventory/stock/{productId}")
    public ResponseEntity<Object> fetchSkuLevel(@PathVariable("productId") UUID productId) {
        return ApiResults.ok(inventory.getStockByProduct(productId));
    }
}
