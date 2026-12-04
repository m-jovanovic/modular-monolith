package io.orbit.modules.catalog.presentation.products;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import io.orbit.modules.catalog.application.products.discontinueproduct.DiscontinueProductCommand;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class DiscontinueProductEndpoint {
    private final CatalogApplicationFacade catalog;

    public DiscontinueProductEndpoint(CatalogApplicationFacade catalog) {
        this.catalog = catalog;
    }

    @PostMapping("/api/catalog/products/{id}/discontinue")
    @RequirePermission("catalog:modify")
    public ResponseEntity<Object> retireSku(@PathVariable("id") UUID id) {
        return ApiResults.noContent(catalog.discontinueProduct(new DiscontinueProductCommand(id)));
    }
}
