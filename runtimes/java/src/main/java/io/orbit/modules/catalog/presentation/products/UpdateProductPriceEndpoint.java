package io.orbit.modules.catalog.presentation.products;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import io.orbit.modules.catalog.application.products.updateproductprice.UpdateProductPriceCommand;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class UpdateProductPriceEndpoint {
    public record SkuPricingBody(BigDecimal unitPrice) {
    }

    private final CatalogApplicationFacade catalog;

    public UpdateProductPriceEndpoint(CatalogApplicationFacade catalog) {
        this.catalog = catalog;
    }

    @PutMapping("/api/catalog/products/{id}/price")
    @RequirePermission("catalog:modify")
    public ResponseEntity<Object> amendPrice(@PathVariable("id") UUID id, @RequestBody SkuPricingBody body) {
        return ApiResults.noContent(catalog.updatePrice(new UpdateProductPriceCommand(id, body.unitPrice())));
    }
}
