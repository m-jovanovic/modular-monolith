package io.orbit.modules.catalog.presentation;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import io.orbit.modules.catalog.application.CatalogContracts.CreateProductCommand;
import io.orbit.modules.catalog.application.CatalogContracts.DiscontinueProductCommand;
import io.orbit.modules.catalog.application.CatalogContracts.PublishProductCommand;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class CatalogProductLifecycleRoutes {
    public record NewSkuPayload(
            UUID categoryId,
            String sku,
            String name,
            String description,
            BigDecimal unitPrice,
            String currency,
            int weightGrams,
            Integer initialStockQuantity,
            Integer reorderThreshold,
            Boolean publishImmediately) {
    }

    private final CatalogApplicationFacade catalog;

    public CatalogProductLifecycleRoutes(CatalogApplicationFacade catalog) {
        this.catalog = catalog;
    }

    @PostMapping("/api/catalog/products")
    @RequirePermission("catalog:modify")
    public ResponseEntity<Object> draftOrPublishSku(@RequestBody NewSkuPayload p) {
        CreateProductCommand cmd = new CreateProductCommand(
                p.categoryId(),
                p.sku(),
                p.name(),
                p.description() != null ? p.description() : "",
                p.unitPrice(),
                p.currency() != null ? p.currency() : "USD",
                p.weightGrams(),
                p.initialStockQuantity() != null ? p.initialStockQuantity() : 0,
                p.reorderThreshold() != null ? p.reorderThreshold() : 5,
                p.publishImmediately() == null || p.publishImmediately());
        return catalog.createProduct(cmd)
                .match(id -> ApiResults.created("/api/catalog/products/" + id, Map.of("productId", id)), ApiResults::problem);
    }

    @PostMapping("/api/catalog/products/{id}/publish")
    @RequirePermission("catalog:modify")
    public ResponseEntity<Object> activateSku(@PathVariable("id") UUID id) {
        return ApiResults.noContent(catalog.publishProduct(new PublishProductCommand(id)));
    }

    @PostMapping("/api/catalog/products/{id}/discontinue")
    @RequirePermission("catalog:modify")
    public ResponseEntity<Object> retireSku(@PathVariable("id") UUID id) {
        return ApiResults.noContent(catalog.discontinueProduct(new DiscontinueProductCommand(id)));
    }
}
