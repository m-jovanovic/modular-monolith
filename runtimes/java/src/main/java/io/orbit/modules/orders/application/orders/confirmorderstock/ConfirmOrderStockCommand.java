package io.orbit.modules.orders.application.orders.confirmorderstock;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record ConfirmOrderStockCommand(UUID orderId) implements ICommand<Void> {
}
