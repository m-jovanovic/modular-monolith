package io.orbit.modules.catalog.presentation.products;

import io.orbit.common.presentation.ApiResults;
import io.orbit.modules.catalog.application.CatalogApplicationFacade;
import io.orbit.modules.catalog.application.products.searchproducts.SearchProductsQuery;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class SearchProductsEndpoint {
    private final CatalogApplicationFacade catalog;

    public SearchProductsEndpoint(CatalogApplicationFacade catalog) {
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
}
