package io.orbit.modules.catalog.presentation;

import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import io.orbit.modules.catalog.application.CatalogContracts.CreateCategoryCommand;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class CatalogCategoryRoutes {
    public record NewCategoryBody(String slug, String name, String description) {
    }

    private final CatalogApplicationFacade catalog;

    public CatalogCategoryRoutes(CatalogApplicationFacade catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/api/catalog/categories")
    public ResponseEntity<Object> fetchCategories() {
        return ApiResults.ok(catalog.getCategories());
    }

    @PostMapping("/api/catalog/categories")
    @RequirePermission("catalog:modify")
    public ResponseEntity<Object> registerCategory(@RequestBody NewCategoryBody body) {
        return catalog.createCategory(new CreateCategoryCommand(body.slug(), body.name(), body.description()))
                .match(id -> ApiResults.created("/api/catalog/categories/" + id, Map.of("categoryId", id)), ApiResults::problem);
    }
}
