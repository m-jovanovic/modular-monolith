package io.orbit.modules.orders.application.abstractions;

import io.orbit.common.application.PagedList;
import java.util.Optional;
import java.util.UUID;

public interface IOrdersReadQueries {
    Optional<OrderRow> findOrderById(UUID orderId);

    PagedList<OrderRow> findOrders(UUID customerId, String status, int page, int pageSize);

    OrdersOverviewRow computeOverview(UUID customerId);
}
