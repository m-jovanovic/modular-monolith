package io.orbit.modules.inventory.application.stock.getstockbyproduct;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.application.abstractions.IInventoryReadQueries;
import io.orbit.modules.inventory.application.stock.getstockitems.StockItemResponse;
import io.orbit.modules.inventory.domain.stock.InventoryErrors;

public final class GetStockByProductQueryHandler implements IQueryHandler<GetStockByProductQuery, StockItemResponse> {
    private final IInventoryReadQueries readQueries;

    public GetStockByProductQueryHandler(IInventoryReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<StockItemResponse> handle(GetStockByProductQuery query) {
        return readQueries.findStockByProductId(query.productId())
                .map(row -> Result.success(StockItemResponse.fromRow(row)))
                .orElseGet(() -> Result.failure(InventoryErrors.stockItemNotFound(query.productId())));
    }
}
