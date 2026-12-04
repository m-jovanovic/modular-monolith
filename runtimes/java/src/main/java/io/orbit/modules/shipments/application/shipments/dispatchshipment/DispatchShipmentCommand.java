package io.orbit.modules.shipments.application.shipments.dispatchshipment;

import io.orbit.common.application.ICommand;
import java.util.UUID;

public record DispatchShipmentCommand(
        UUID shipmentId,
        String carrier,
        String trackingCode) implements ICommand<Void> {
}
