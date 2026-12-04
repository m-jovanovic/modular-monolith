package io.orbit.modules.orders.domain.orders;

import java.util.Optional;
import java.util.UUID;

public interface IOrderRepository {
    Optional<Order> getOrderById(UUID id);

    void insert(Order order);

    void update(Order order);
}
