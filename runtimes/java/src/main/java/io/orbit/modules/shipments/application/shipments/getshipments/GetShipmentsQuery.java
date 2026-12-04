package io.orbit.modules.shipments.application.shipments.getshipments;

import io.orbit.common.application.IQuery;
import io.orbit.modules.shipments.application.shipments.getshipmentbyid.ShipmentResponse;
import java.util.List;

public record GetShipmentsQuery(String status) implements IQuery<List<ShipmentResponse>> {
}
