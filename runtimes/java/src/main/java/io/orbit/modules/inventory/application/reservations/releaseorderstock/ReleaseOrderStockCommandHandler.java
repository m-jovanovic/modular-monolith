package io.orbit.modules.inventory.application.reservations.releaseorderstock;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.domain.abstractions.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.reservations.IStockReservationRepository;
import io.orbit.modules.inventory.domain.reservations.ReservationStatus;
import io.orbit.modules.inventory.domain.reservations.StockReservation;
import io.orbit.modules.inventory.domain.stock.IStockRepository;
import io.orbit.modules.inventory.domain.stock.StockItem;
import io.orbit.modules.inventory.domain.stock.StockMovement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class ReleaseOrderStockCommandHandler implements ICommandHandler<ReleaseOrderStockCommand, Void> {
    private final IStockRepository stockRepo;
    private final IStockReservationRepository reservationRepo;
    private final IDateTimeProvider clock;
    private final IInventoryUnitOfWork uow;

    public ReleaseOrderStockCommandHandler(
            IStockRepository stockRepo,
            IStockReservationRepository reservationRepo,
            IDateTimeProvider clock,
            IInventoryUnitOfWork uow) {
        this.stockRepo = stockRepo;
        this.reservationRepo = reservationRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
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
