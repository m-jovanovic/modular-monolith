package io.orbit.modules.inventory.application.stock.getstockbyproduct;

import io.orbit.common.application.IQuery;
import io.orbit.modules.inventory.application.stock.getstockitems.StockItemResponse;
import java.util.UUID;

public record GetStockByProductQuery(UUID productId) implements IQuery<StockItemResponse> {
}
