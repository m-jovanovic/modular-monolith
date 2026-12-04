package io.orbit.modules.catalog.presentation.products;

import io.orbit.common.presentation.ApiResults;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class GetProductByIdEndpoint {
    private final CatalogApplicationFacade catalog;

    public GetProductByIdEndpoint(CatalogApplicationFacade catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/api/catalog/products/{id}")
    public ResponseEntity<Object> fetchSkuById(@PathVariable("id") UUID id) {
        return ApiResults.ok(catalog.getProductById(id));
    }
}
