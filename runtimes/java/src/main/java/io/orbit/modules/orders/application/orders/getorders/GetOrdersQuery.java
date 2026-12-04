package io.orbit.modules.orders.application.orders.getorders;

import io.orbit.common.application.IQuery;
import io.orbit.common.application.PagedList;
import io.orbit.modules.orders.application.orders.getorderbyid.OrderResponse;
import java.util.UUID;

public record GetOrdersQuery(
        UUID customerId,
        String status,
        int page,
        int pageSize) implements IQuery<PagedList<OrderResponse>> {
}
