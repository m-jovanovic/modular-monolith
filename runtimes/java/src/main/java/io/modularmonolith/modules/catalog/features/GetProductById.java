package io.modularmonolith.modules.catalog.features;

import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.catalog.database.CatalogReadQueries;
import io.modularmonolith.modules.catalog.database.ProductResponse;
import io.modularmonolith.modules.catalog.domain.products.ProductErrors;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

public final class GetProductById {
    private GetProductById() {
    }

    public static record GetProductByIdQuery(UUID productId) {
    }

    public static final class GetProductByIdQueryHandler {
        private final CatalogReadQueries readQueries;

        public GetProductByIdQueryHandler(CatalogReadQueries readQueries) {
            this.readQueries = readQueries;
        }
        public Result<ProductResponse> handle(GetProductByIdQuery query) {
            return readQueries.findProductById(query.productId())
                    .map(Result::success)
                    .orElseGet(() -> Result.failure(ProductErrors.notFound(query.productId())));
        }
    }

    @RestController
    public static final class GetProductByIdEndpoint {
        private final GetProductByIdQueryHandler getProductByIdHandler;

        public GetProductByIdEndpoint(GetProductByIdQueryHandler getProductByIdHandler) {
            this.getProductByIdHandler = getProductByIdHandler;
        }

        @GetMapping("/api/catalog/products/{id}")
        public ResponseEntity<Object> fetchSkuById(@PathVariable("id") UUID id) {
            return ApiResults.ok(getProductByIdHandler.handle(new GetProductByIdQuery(id)));
        }
    }
}
