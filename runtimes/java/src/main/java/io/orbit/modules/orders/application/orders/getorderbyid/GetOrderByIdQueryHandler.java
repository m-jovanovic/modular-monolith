package io.orbit.modules.orders.application.orders.getorderbyid;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.application.abstractions.IOrdersReadQueries;
import io.orbit.modules.orders.domain.orders.OrderErrors;

public final class GetOrderByIdQueryHandler implements IQueryHandler<GetOrderByIdQuery, OrderResponse> {
    private final IOrdersReadQueries readQueries;

    public GetOrderByIdQueryHandler(IOrdersReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<OrderResponse> handle(GetOrderByIdQuery query) {
        return readQueries.findOrderById(query.orderId())
                .filter(row -> query.customerId() == null || query.customerId().equals(row.customerId()))
                .map(row -> Result.success(OrderResponse.fromRow(row)))
                .orElseGet(() -> Result.failure(OrderErrors.notFound(query.orderId())));
    }
}
