package io.orbit.modules.shipments.domain.shipments;

import java.util.Optional;
import java.util.UUID;

public interface IShipmentRepository {
    Optional<Shipment> getById(UUID id);

    Optional<Shipment> getByOrderId(UUID orderId);

    void insert(Shipment shipment);

    void update(Shipment shipment);
}
