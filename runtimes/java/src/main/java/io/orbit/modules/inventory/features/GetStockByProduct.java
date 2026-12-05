package io.orbit.modules.inventory.features;

import io.orbit.common.application.IQuery;
import io.orbit.common.domain.Result;
import io.orbit.common.presentation.ApiResults;
import io.orbit.modules.inventory.database.InventoryReadQueries;
import io.orbit.modules.inventory.domain.stock.InventoryErrors;
import io.orbit.modules.inventory.features.GetStockItems.StockItemResponse;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** The GetStockByProduct use case: its request types, handler, endpoint and event handlers. */
public final class GetStockByProduct {
    private GetStockByProduct() {
    }

    public static record GetStockByProductQuery(UUID productId) implements IQuery<StockItemResponse> {
    }

    public static final class GetStockByProductQueryHandler {
        private final InventoryReadQueries readQueries;

        public GetStockByProductQueryHandler(InventoryReadQueries readQueries) {
            this.readQueries = readQueries;
        }
        public Result<StockItemResponse> handle(GetStockByProductQuery query) {
            return readQueries.findStockByProductId(query.productId())
                    .map(row -> Result.success(StockItemResponse.fromRow(row)))
                    .orElseGet(() -> Result.failure(InventoryErrors.stockItemNotFound(query.productId())));
        }
    }

    @RestController
    public static final class GetStockByProductEndpoint {
        private final GetStockByProductQueryHandler getStockByProductHandler;

        public GetStockByProductEndpoint(GetStockByProductQueryHandler getStockByProductHandler) {
            this.getStockByProductHandler = getStockByProductHandler;
        }

        @GetMapping("/api/inventory/stock/{productId}")
        public ResponseEntity<Object> fetchSkuLevel(@PathVariable("productId") UUID productId) {
            return ApiResults.ok(getStockByProductHandler.handle(new GetStockByProductQuery(productId)));
        }
    }
}
