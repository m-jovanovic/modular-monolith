package io.orbit.modules.shipments.application.shipments.getshipmentbyid;

import io.orbit.common.application.IQuery;
import java.util.UUID;

public record GetShipmentByIdQuery(UUID shipmentId, UUID customerId) implements IQuery<ShipmentResponse> {
}
