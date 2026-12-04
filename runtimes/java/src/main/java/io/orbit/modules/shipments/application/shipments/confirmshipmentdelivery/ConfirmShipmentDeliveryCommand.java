package io.orbit.modules.shipments.application.shipments.confirmshipmentdelivery;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record ConfirmShipmentDeliveryCommand(UUID shipmentId) implements ICommand<Void> {
}
