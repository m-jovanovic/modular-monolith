package io.orbit.modules.shipments.application.shipments.startshipmentpicking;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record StartShipmentPickingCommand(UUID shipmentId) implements ICommand<Void> {
}
