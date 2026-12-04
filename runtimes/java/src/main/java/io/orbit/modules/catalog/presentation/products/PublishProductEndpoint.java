package io.orbit.modules.catalog.presentation.products;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import io.orbit.modules.catalog.application.products.publishproduct.PublishProductCommand;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class PublishProductEndpoint {
    private final CatalogApplicationFacade catalog;

    public PublishProductEndpoint(CatalogApplicationFacade catalog) {
        this.catalog = catalog;
    }

    @PostMapping("/api/catalog/products/{id}/publish")
    @RequirePermission("catalog:modify")
    public ResponseEntity<Object> activateSku(@PathVariable("id") UUID id) {
        return ApiResults.noContent(catalog.publishProduct(new PublishProductCommand(id)));
    }
}
