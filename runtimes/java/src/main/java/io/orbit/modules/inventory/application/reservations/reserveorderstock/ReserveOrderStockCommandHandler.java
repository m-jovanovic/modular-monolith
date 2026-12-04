package io.orbit.modules.inventory.application.reservations.reserveorderstock;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.domain.abstractions.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.reservations.IStockReservationRepository;
import io.orbit.modules.inventory.domain.reservations.ReservedLineSnapshot;
import io.orbit.modules.inventory.domain.reservations.StockReservation;
import io.orbit.modules.inventory.domain.stock.IStockRepository;
import io.orbit.modules.inventory.domain.stock.StockItem;
import io.orbit.modules.inventory.domain.stock.StockMovement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ReserveOrderStockCommandHandler implements ICommandHandler<ReserveOrderStockCommand, Void> {
    private final IStockRepository stockRepo;
    private final IStockReservationRepository reservationRepo;
    private final IDateTimeProvider clock;
    private final IInventoryUnitOfWork uow;

    public ReserveOrderStockCommandHandler(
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
    public Result<Void> handle(ReserveOrderStockCommand cmd) {
        return uow.inTransaction(() -> {
            reservationRepo.lockOrder(cmd.orderId());
            if (reservationRepo.isCancelled(cmd.orderId())) {
                return Result.success();
            }
            if (reservationRepo.getReservationByOrderId(cmd.orderId()).isPresent()) {
                return Result.success();
            }
            Instant now = clock.utcNow();
            List<UUID> sortedIds = cmd.lines().stream()
                    .map(ReserveOrderStockLine::productId).distinct().sorted().toList();
            Map<UUID, StockItem> locked = stockRepo.getByProductIdsForUpdate(sortedIds);

            List<String> shortages = new ArrayList<>();
            for (ReserveOrderStockLine line : cmd.lines()) {
                StockItem item = locked.get(line.productId());
                if (item == null) {
                    shortages.add("SKU '" + line.sku() + "' has not been provisioned in warehouse inventory.");
                } else if (item.availableQuantity() < line.quantity()) {
                    shortages.add("SKU '" + item.sku() + "' requested " + line.quantity()
                            + " but only " + item.availableQuantity() + " available.");
                }
            }

            if (!shortages.isEmpty()) {
                StockReservation rejected = StockReservation.createRejected(
                        cmd.orderId(), cmd.orderNumber(), cmd.recipientName(), String.join(" ", shortages), now);
                reservationRepo.insertReservation(rejected);
                return Result.success();
            }

            List<ReservedLineSnapshot> snapshots = new ArrayList<>(cmd.lines().size());
            for (ReserveOrderStockLine line : cmd.lines()) {
                StockItem item = locked.get(line.productId());
                Result<StockMovement> mov = item.reserve(line.quantity(), cmd.orderNumber(), now);
                if (mov.isFailure()) {
                    return Result.failure(mov.error());
                }
                stockRepo.updateStockItem(item);
                stockRepo.insertMovement(mov.value());
                snapshots.add(new ReservedLineSnapshot(line.productId(), item.sku(), item.productName(), line.quantity()));
            }

            StockReservation reserved = StockReservation.createReserved(
                    cmd.orderId(), cmd.customerId(), cmd.orderNumber(), cmd.recipientName(),
                    cmd.shippingStreet(), cmd.shippingCity(), cmd.shippingCountry(), cmd.shippingPostalCode(),
                    snapshots, now);
            reservationRepo.insertReservation(reserved);
            return Result.success();
        });
    }
}
