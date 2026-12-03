package io.orbit.modules.catalog.presentation;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import io.orbit.modules.catalog.application.CatalogContracts.UpdateProductDetailsCommand;
import io.orbit.modules.catalog.application.CatalogContracts.UpdateProductPriceCommand;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class CatalogProductUpdateRoutes {
    public record SkuMetadataBody(String name, String description, int weightGrams) {
    }

    public record SkuPricingBody(BigDecimal unitPrice) {
    }

    private final CatalogApplicationFacade catalog;

    public CatalogProductUpdateRoutes(CatalogApplicationFacade catalog) {
        this.catalog = catalog;
    }

    @PutMapping("/api/catalog/products/{id}")
    @RequirePermission("catalog:modify")
    public ResponseEntity<Object> amendMetadata(@PathVariable("id") UUID id, @RequestBody SkuMetadataBody body) {
        return ApiResults.noContent(catalog.updateDetails(new UpdateProductDetailsCommand(
                id, body.name(), body.description() != null ? body.description() : "", body.weightGrams())));
    }

    @PutMapping("/api/catalog/products/{id}/price")
    @RequirePermission("catalog:modify")
    public ResponseEntity<Object> amendPrice(@PathVariable("id") UUID id, @RequestBody SkuPricingBody body) {
        return ApiResults.noContent(catalog.updatePrice(new UpdateProductPriceCommand(id, body.unitPrice())));
    }
}
