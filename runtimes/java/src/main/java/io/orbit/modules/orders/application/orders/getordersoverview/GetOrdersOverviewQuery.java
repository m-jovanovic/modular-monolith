package io.orbit.modules.orders.application.orders.getordersoverview;

import io.orbit.common.application.IQuery;
import java.util.UUID;

public record GetOrdersOverviewQuery(UUID customerId) implements IQuery<OrdersOverviewResponse> {
}
