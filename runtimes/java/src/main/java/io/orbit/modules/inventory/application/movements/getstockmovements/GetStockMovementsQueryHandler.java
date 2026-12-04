package io.orbit.modules.inventory.application.movements.getstockmovements;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.application.abstractions.IInventoryReadQueries;
import java.util.List;

public final class GetStockMovementsQueryHandler
        implements IQueryHandler<GetStockMovementsQuery, List<StockMovementResponse>> {
    private final IInventoryReadQueries readQueries;

    public GetStockMovementsQueryHandler(IInventoryReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<List<StockMovementResponse>> handle(GetStockMovementsQuery query) {
        return Result.success(readQueries.findMovements(query.productId(), Math.clamp(query.limit(), 1, 200)).stream()
                .map(StockMovementResponse::fromRow)
                .toList());
    }
}
