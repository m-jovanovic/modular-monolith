package io.orbit.modules.orders.application.orders.getorderbyid;

import io.orbit.common.application.IQuery;
import java.util.UUID;

public record GetOrderByIdQuery(UUID orderId, UUID customerId) implements IQuery<OrderResponse> {
}
