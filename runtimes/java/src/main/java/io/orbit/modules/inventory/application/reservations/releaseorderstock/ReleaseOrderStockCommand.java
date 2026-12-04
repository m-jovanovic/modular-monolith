package io.orbit.modules.inventory.application.reservations.releaseorderstock;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record ReleaseOrderStockCommand(UUID orderId, String orderNumber) implements ICommand<Void> {
}
