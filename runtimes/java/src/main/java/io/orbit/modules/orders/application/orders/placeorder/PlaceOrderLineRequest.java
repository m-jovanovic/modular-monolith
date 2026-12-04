package io.orbit.modules.orders.application.orders.placeorder;

import java.util.UUID;

public record PlaceOrderLineRequest(UUID productId, int quantity) {
}
