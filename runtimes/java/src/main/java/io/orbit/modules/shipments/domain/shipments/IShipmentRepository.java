package io.orbit.modules.shipments.domain.shipments;

import java.util.Optional;
import java.util.UUID;

public interface IShipmentRepository {
    void lockOrder(UUID orderId);

    boolean isCancelled(UUID orderId);

    void recordCancellation(UUID orderId);

    Optional<Shipment> getById(UUID id);

    Optional<Shipment> getByOrderId(UUID orderId);

    void insert(Shipment shipment, UUID customerId);

    void update(Shipment shipment);
}
