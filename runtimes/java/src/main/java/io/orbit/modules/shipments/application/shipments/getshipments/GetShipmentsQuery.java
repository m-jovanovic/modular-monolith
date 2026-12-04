package io.orbit.modules.shipments.application.shipments.getshipments;

import io.orbit.common.application.IQuery;
import io.orbit.modules.shipments.application.shipments.getshipmentbyid.ShipmentResponse;
import java.util.List;

import java.util.UUID;

public record GetShipmentsQuery(String status, UUID customerId) implements IQuery<List<ShipmentResponse>> {
}
