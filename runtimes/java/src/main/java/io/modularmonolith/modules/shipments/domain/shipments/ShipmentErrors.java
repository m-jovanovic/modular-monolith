package io.modularmonolith.modules.shipments.domain.shipments;

import io.modularmonolith.common.domain.DomainError;
import java.util.UUID;

public final class ShipmentErrors {
    private ShipmentErrors() {
    }

    public static DomainError notFound(UUID shipmentId) {
        return DomainError.notFound("Shipments.NotFound", "Shipment '" + shipmentId + "' was not found.");
    }

    public static DomainError invalidTransition(ShipmentStatus current, String action) {
        return DomainError.conflict(
                "Shipments.InvalidTransition",
                "Cannot perform '" + action + "' when shipment is in status '" + current + "'.");
    }
}
