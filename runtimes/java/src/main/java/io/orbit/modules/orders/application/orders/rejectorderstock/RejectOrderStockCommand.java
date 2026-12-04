package io.orbit.modules.orders.application.orders.rejectorderstock;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record RejectOrderStockCommand(UUID orderId, String reason) implements ICommand<Void> {
}
