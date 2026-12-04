package io.orbit.modules.catalog.presentation.products;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import io.orbit.modules.catalog.application.products.updateproductdetails.UpdateProductDetailsCommand;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class UpdateProductDetailsEndpoint {
    public record SkuMetadataBody(String name, String description, int weightGrams) {
    }

    private final CatalogApplicationFacade catalog;

    public UpdateProductDetailsEndpoint(CatalogApplicationFacade catalog) {
        this.catalog = catalog;
    }

    @PutMapping("/api/catalog/products/{id}")
    @RequirePermission("catalog:modify")
    public ResponseEntity<Object> amendMetadata(@PathVariable("id") UUID id, @RequestBody SkuMetadataBody body) {
        return ApiResults.noContent(catalog.updateDetails(new UpdateProductDetailsCommand(
                id, body.name(), body.description() != null ? body.description() : "", body.weightGrams())));
    }
}
