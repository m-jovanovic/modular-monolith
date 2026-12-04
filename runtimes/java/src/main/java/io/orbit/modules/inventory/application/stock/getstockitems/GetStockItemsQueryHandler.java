package io.orbit.modules.inventory.application.stock.getstockitems;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.application.abstractions.IInventoryReadQueries;
import java.util.List;

public final class GetStockItemsQueryHandler implements IQueryHandler<GetStockItemsQuery, List<StockItemResponse>> {
    private final IInventoryReadQueries readQueries;

    public GetStockItemsQueryHandler(IInventoryReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<List<StockItemResponse>> handle(GetStockItemsQuery query) {
        return Result.success(readQueries.findStockItems(query.lowStockOnly()).stream()
                .map(StockItemResponse::fromRow)
                .toList());
    }
}
