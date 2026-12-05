package io.orbit.modules.inventory.features;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.database.InventoryDb;
import io.orbit.modules.inventory.database.StockRepository;
import io.orbit.modules.inventory.database.StockReservationRepository;
import io.orbit.modules.inventory.domain.reservations.ReservationStatus;
import io.orbit.modules.inventory.domain.reservations.StockReservation;
import io.orbit.modules.inventory.domain.stock.StockItem;
import io.orbit.modules.inventory.domain.stock.StockMovement;
import io.orbit.modules.shipments.contracts.ShipmentDispatchedIntegrationEvent;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** The CommitDispatchedStock use case: its request types, handler, endpoint and event handlers. */
public final class CommitDispatchedStock {
    private CommitDispatchedStock() {
    }

    public static record CommitDispatchedStockCommand(UUID orderId, String shipmentNumber) implements ICommand<Void> {
    }

    public static final class CommitDispatchedStockCommandHandler {
        private final StockRepository stockRepo;
        private final StockReservationRepository reservationRepo;
        private final IDateTimeProvider clock;
        private final InventoryDb uow;

        public CommitDispatchedStockCommandHandler(
                StockRepository stockRepo,
                StockReservationRepository reservationRepo,
                IDateTimeProvider clock,
                InventoryDb uow) {
            this.stockRepo = stockRepo;
            this.reservationRepo = reservationRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(CommitDispatchedStockCommand cmd) {
            return uow.inTransaction(() -> {
                Optional<StockReservation> opt = reservationRepo.getReservationByOrderId(cmd.orderId());
                if (opt.isEmpty() || opt.get().status() != ReservationStatus.Reserved) {
                    return Result.success();
                }
                StockReservation resv = opt.get();
                Instant now = clock.utcNow();
                List<UUID> ids = resv.lines().stream().map(StockReservation.ReservationLine::productId).distinct().sorted().toList();
                Map<UUID, StockItem> locked = stockRepo.getByProductIdsForUpdate(ids);
                if (!resv.markCommitted(now)) {
                    return Result.success();
                }
                for (StockReservation.ReservationLine line : resv.lines()) {
                    StockItem item = locked.get(line.productId());
                    if (item != null) {
                        StockMovement mov = item.commitDispatch(line.quantity(), cmd.shipmentNumber(), now);
                        stockRepo.updateStockItem(item);
                        stockRepo.insertMovement(mov);
                    }
                }
                reservationRepo.updateReservation(resv);
                return Result.success();
            });
        }
    }

    public static final class ShipmentDispatchedIntegrationEventHandler
            implements IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
        private final Function<CommitDispatchedStockCommand, Result<Void>> handler;

        public ShipmentDispatchedIntegrationEventHandler(Function<CommitDispatchedStockCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<ShipmentDispatchedIntegrationEvent> eventType() {
            return ShipmentDispatchedIntegrationEvent.class;
        }

        @Override
        public void handle(ShipmentDispatchedIntegrationEvent ev) {
            Result<Void> r = handler.apply(new CommitDispatchedStockCommand(ev.orderId(), ev.shipmentNumber()));
            if (r.isFailure()) {
                throw new OrbitException("CommitDispatchedStockCommand", r.error());
            }
        }
    }
}
