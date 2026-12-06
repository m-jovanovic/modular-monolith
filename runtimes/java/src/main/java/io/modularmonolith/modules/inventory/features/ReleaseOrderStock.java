package io.modularmonolith.modules.inventory.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IIntegrationEventHandler;
import io.modularmonolith.common.application.AppException;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.modules.inventory.database.InventoryDb;
import io.modularmonolith.modules.inventory.database.StockRepository;
import io.modularmonolith.modules.inventory.database.StockReservationRepository;
import io.modularmonolith.modules.inventory.domain.reservations.ReservationStatus;
import io.modularmonolith.modules.inventory.domain.reservations.StockReservation;
import io.modularmonolith.modules.inventory.domain.stock.StockItem;
import io.modularmonolith.modules.inventory.domain.stock.StockMovement;
import io.modularmonolith.modules.orders.contracts.OrderCancelledIntegrationEvent;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** The ReleaseOrderStock use case: its request types, handler, endpoint and event handlers. */
public final class ReleaseOrderStock {
    private ReleaseOrderStock() {
    }

    public static final class OrderCancelledIntegrationEventHandler
            implements IIntegrationEventHandler<OrderCancelledIntegrationEvent> {
        private final Function<ReleaseOrderStockCommand, Result<Void>> handler;

        public OrderCancelledIntegrationEventHandler(Function<ReleaseOrderStockCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<OrderCancelledIntegrationEvent> eventType() {
            return OrderCancelledIntegrationEvent.class;
        }

        @Override
        public void handle(OrderCancelledIntegrationEvent ev) {
            Result<Void> r = handler.apply(new ReleaseOrderStockCommand(ev.orderId(), ev.orderNumber()));
            if (r.isFailure()) {
                throw new AppException("ReleaseOrderStockCommand", r.error());
            }
        }
    }

    public static record ReleaseOrderStockCommand(UUID orderId, String orderNumber) implements ICommand<Void> {
    }

    public static final class ReleaseOrderStockCommandHandler {
        private final StockRepository stockRepo;
        private final StockReservationRepository reservationRepo;
        private final IDateTimeProvider clock;
        private final InventoryDb uow;

        public ReleaseOrderStockCommandHandler(
                StockRepository stockRepo,
                StockReservationRepository reservationRepo,
                IDateTimeProvider clock,
                InventoryDb uow) {
            this.stockRepo = stockRepo;
            this.reservationRepo = reservationRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(ReleaseOrderStockCommand cmd) {
            return uow.inTransaction(() -> {
                reservationRepo.lockOrder(cmd.orderId());
                reservationRepo.recordCancellation(cmd.orderId());
                Optional<StockReservation> opt = reservationRepo.getReservationByOrderId(cmd.orderId());
                if (opt.isEmpty() || opt.get().status() != ReservationStatus.Reserved) {
                    return Result.success();
                }
                StockReservation resv = opt.get();
                Instant now = clock.utcNow();
                List<UUID> ids = resv.lines().stream().map(StockReservation.ReservationLine::productId).distinct().sorted().toList();
                Map<UUID, StockItem> locked = stockRepo.getByProductIdsForUpdate(ids);
                if (!resv.markReleased(now)) {
                    return Result.success();
                }
                for (StockReservation.ReservationLine line : resv.lines()) {
                    StockItem item = locked.get(line.productId());
                    if (item != null) {
                        StockMovement mov = item.releaseReservation(line.quantity(), cmd.orderNumber(), now);
                        stockRepo.updateStockItem(item);
                        stockRepo.insertMovement(mov);
                    }
                }
                reservationRepo.updateReservation(resv);
                return Result.success();
            });
        }
    }
}
