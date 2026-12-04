package io.orbit.modules.inventory.domain.reservations;

import java.util.Optional;
import java.util.UUID;

public interface IStockReservationRepository {
    void lockOrder(UUID orderId);

    boolean isCancelled(UUID orderId);

    void recordCancellation(UUID orderId);

    Optional<StockReservation> getReservationByOrderId(UUID orderId);

    void insertReservation(StockReservation reservation);

    void updateReservation(StockReservation reservation);
}
