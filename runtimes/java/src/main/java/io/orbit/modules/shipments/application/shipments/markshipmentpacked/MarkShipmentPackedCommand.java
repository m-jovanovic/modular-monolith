package io.orbit.modules.shipments.application.shipments.markshipmentpacked;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record MarkShipmentPackedCommand(UUID shipmentId) implements ICommand<Void> {
}
