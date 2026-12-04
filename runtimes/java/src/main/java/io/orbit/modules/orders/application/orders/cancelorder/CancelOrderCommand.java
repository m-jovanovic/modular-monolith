package io.orbit.modules.orders.application.orders.cancelorder;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record CancelOrderCommand(UUID orderId, String reason) implements ICommand<Void> {
}
