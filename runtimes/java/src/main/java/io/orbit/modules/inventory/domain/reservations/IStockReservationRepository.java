package io.orbit.modules.inventory.domain.reservations;

import java.util.Optional;
import java.util.UUID;

public interface IStockReservationRepository {
    Optional<StockReservation> getReservationByOrderId(UUID orderId);

    void insertReservation(StockReservation reservation);

    void updateReservation(StockReservation reservation);
}
