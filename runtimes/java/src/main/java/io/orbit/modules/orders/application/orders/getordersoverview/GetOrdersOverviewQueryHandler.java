package io.orbit.modules.orders.application.orders.getordersoverview;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.application.abstractions.IOrdersReadQueries;

public final class GetOrdersOverviewQueryHandler
        implements IQueryHandler<GetOrdersOverviewQuery, OrdersOverviewResponse> {
    private final IOrdersReadQueries readQueries;

    public GetOrdersOverviewQueryHandler(IOrdersReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<OrdersOverviewResponse> handle(GetOrdersOverviewQuery query) {
        return Result.success(OrdersOverviewResponse.fromRow(readQueries.computeOverview(query.customerId())));
    }
}
