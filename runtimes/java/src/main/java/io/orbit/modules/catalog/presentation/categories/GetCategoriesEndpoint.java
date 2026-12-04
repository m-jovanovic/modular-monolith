package io.orbit.modules.catalog.presentation.categories;

import io.orbit.common.presentation.ApiResults;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class GetCategoriesEndpoint {
    private final CatalogApplicationFacade catalog;

    public GetCategoriesEndpoint(CatalogApplicationFacade catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/api/catalog/categories")
    public ResponseEntity<Object> fetchCategories() {
        return ApiResults.ok(catalog.getCategories());
    }
}
