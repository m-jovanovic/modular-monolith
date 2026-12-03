package io.orbit.modules.catalog.presentation;

import io.orbit.common.presentation.ApiResults;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import io.orbit.modules.catalog.application.CatalogContracts.SearchProductsQuery;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class CatalogProductReadRoutes {
    private final CatalogApplicationFacade catalog;

    public CatalogProductReadRoutes(CatalogApplicationFacade catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/api/catalog/products")
    public ResponseEntity<Object> querySkuCatalog(
            @RequestParam(name = "search", required = false) String search,
            @RequestParam(name = "categoryId", required = false) UUID categoryId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "page", required = false) Integer page,
            @RequestParam(name = "pageSize", required = false) Integer pageSize) {
        return ApiResults.ok(catalog.searchProducts(new SearchProductsQuery(
                search,
                categoryId,
                status,
                page != null ? page : 1,
                pageSize != null ? pageSize : 25)));
    }

    @GetMapping("/api/catalog/products/{id}")
    public ResponseEntity<Object> fetchSkuById(@PathVariable("id") UUID id) {
        return ApiResults.ok(catalog.getProductById(id));
    }
}
