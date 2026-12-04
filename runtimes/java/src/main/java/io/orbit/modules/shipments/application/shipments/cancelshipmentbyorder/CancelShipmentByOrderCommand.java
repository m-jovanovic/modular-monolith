package io.orbit.modules.shipments.application.shipments.cancelshipmentbyorder;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record CancelShipmentByOrderCommand(UUID orderId) implements ICommand<Void> {
}
