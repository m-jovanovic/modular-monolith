package io.modularmonolith.modules.inventory.features;

import io.modularmonolith.common.PagedList;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.web.ApiResults;
import io.modularmonolith.modules.inventory.database.InventoryReadQueries;
import io.modularmonolith.modules.inventory.database.StockItemResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

public final class GetStockItems {
    private GetStockItems() {
    }

    public static record GetStockItemsQuery(
            boolean lowStockOnly, String status, String search, boolean lowStockFirst, Integer page, Integer pageSize) {
    }

    public static final class GetStockItemsQueryHandler {
        private final InventoryReadQueries readQueries;

        public GetStockItemsQueryHandler(InventoryReadQueries readQueries) {
            this.readQueries = readQueries;
        }
        public Result<PagedList<StockItemResponse>> handle(GetStockItemsQuery query) {
            PagedList.Paging paging = PagedList.normalize(query.page(), query.pageSize());
            String search = (query.search() == null || query.search().isBlank()) ? null : query.search().trim();
            String status = (query.status() == null || query.status().isBlank()) ? null : query.status().trim();
            return Result.success(readQueries.findStockItems(query.lowStockOnly(), status, search, query.lowStockFirst(), paging));
        }
    }

    @RestController
    public static final class GetStockItemsEndpoint {
        private final GetStockItemsQueryHandler getStockItemsHandler;

        public GetStockItemsEndpoint(GetStockItemsQueryHandler getStockItemsHandler) {
            this.getStockItemsHandler = getStockItemsHandler;
        }

        @GetMapping("/api/inventory/stock")
        public ResponseEntity<Object> listWarehouseLevels(
                @RequestParam(name = "lowStockOnly", required = false) Boolean lowStockOnly,
                @RequestParam(required = false) String status,
                @RequestParam(required = false) String search,
                @RequestParam(required = false) Boolean lowStockFirst,
                @RequestParam(required = false) Integer page,
                @RequestParam(required = false) Integer pageSize) {
            return ApiResults.ok(getStockItemsHandler.handle(
                    new GetStockItemsQuery(
                            Boolean.TRUE.equals(lowStockOnly), status, search, Boolean.TRUE.equals(lowStockFirst), page, pageSize)));
        }
    }
}
