package io.orbit.modules.shipments.application.shipments.getshipmentbyid;

import io.orbit.common.application.IQuery;
import java.util.UUID;

public record GetShipmentByIdQuery(UUID shipmentId) implements IQuery<ShipmentResponse> {
}
