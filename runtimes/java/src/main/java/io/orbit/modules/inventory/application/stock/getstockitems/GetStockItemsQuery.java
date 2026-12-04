package io.orbit.modules.inventory.application.stock.getstockitems;

import io.orbit.common.application.IQuery;
import java.util.List;

public record GetStockItemsQuery(boolean lowStockOnly) implements IQuery<List<StockItemResponse>> {
}
