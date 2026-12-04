package io.orbit.modules.shipments.application.abstractions;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IShipmentsReadQueries {
    List<ShipmentRow> findShipments(String status, UUID customerId);

    Optional<ShipmentRow> findShipmentById(UUID shipmentId, UUID customerId);
}
