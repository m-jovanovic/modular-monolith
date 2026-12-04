package io.orbit.modules.orders.application.orders.cancelorder;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record CancelOrderCommand(UUID orderId, String reason, UUID customerId) implements ICommand<Void> {
    public CancelOrderCommand(UUID orderId, String reason) {
        this(orderId, reason, null);
    }
}
