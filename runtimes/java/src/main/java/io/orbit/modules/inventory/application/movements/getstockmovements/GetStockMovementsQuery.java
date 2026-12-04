package io.orbit.modules.inventory.application.movements.getstockmovements;

import io.orbit.common.application.IQuery;
import java.util.List;
import java.util.UUID;

public record GetStockMovementsQuery(UUID productId, int limit) implements IQuery<List<StockMovementResponse>> {
}
