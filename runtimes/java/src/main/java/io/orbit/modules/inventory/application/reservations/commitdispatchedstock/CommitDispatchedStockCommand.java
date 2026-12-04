package io.orbit.modules.inventory.application.reservations.commitdispatchedstock;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record CommitDispatchedStockCommand(UUID orderId, String shipmentNumber) implements ICommand<Void> {
}
