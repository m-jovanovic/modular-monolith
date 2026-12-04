package io.orbit.modules.orders.application.orders.markorderdelivered;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record MarkOrderDeliveredCommand(UUID orderId) implements ICommand<Void> {
}
