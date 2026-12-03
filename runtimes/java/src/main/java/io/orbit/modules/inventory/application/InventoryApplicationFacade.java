package io.orbit.modules.inventory.application;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.inventory.application.InventoryContracts.AdjustStockCommand;
import io.orbit.modules.inventory.application.InventoryContracts.CommitDispatchedStockCommand;
import io.orbit.modules.inventory.application.InventoryContracts.IInventoryReadQueries;
import io.orbit.modules.inventory.application.InventoryContracts.MarkStockDiscontinuedCommand;
import io.orbit.modules.inventory.application.InventoryContracts.ProvisionStockItemCommand;
import io.orbit.modules.inventory.application.InventoryContracts.ReleaseOrderStockCommand;
import io.orbit.modules.inventory.application.InventoryContracts.ReserveOrderStockCommand;
import io.orbit.modules.inventory.application.InventoryContracts.ReserveOrderStockLine;
import io.orbit.modules.inventory.application.InventoryContracts.RestockItemCommand;
import io.orbit.modules.inventory.application.InventoryContracts.StockItemResponse;
import io.orbit.modules.inventory.application.InventoryContracts.StockMovementResponse;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.IStockRepository;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.InventoryErrors;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.ReservationStatus;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.ReservedLineSnapshot;
import io.orbit.modules.inventory.domain.StockItem;
import io.orbit.modules.inventory.domain.StockMovement;
import io.orbit.modules.inventory.domain.StockReservation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class InventoryApplicationFacade {
    private final IStockRepository stockRepo;
    private final IInventoryReadQueries readQueries;
    private final IDateTimeProvider clock;
    private final IInventoryUnitOfWork uow;

    public InventoryApplicationFacade(
            IStockRepository stockRepo,
            IInventoryReadQueries readQueries,
            IDateTimeProvider clock,
            IInventoryUnitOfWork uow) {
        this.stockRepo = stockRepo;
        this.readQueries = readQueries;
        this.clock = clock;
        this.uow = uow;
    }

    public Result<Void> provisionStockItem(ProvisionStockItemCommand cmd) {
        return uow.inTransaction(() -> {
            if (stockRepo.getByProductId(cmd.productId()).isPresent()) {
                return Result.success();
            }
            StockItem.ProvisionedStock prov = StockItem.provision(
                    cmd.productId(), cmd.sku(), cmd.productName(), cmd.initialQuantity(), cmd.reorderThreshold(), clock.utcNow());
            stockRepo.insertStockItem(prov.item());
            if (prov.initialMovement() != null) {
                stockRepo.insertMovement(prov.initialMovement());
            }
            return Result.success();
        });
    }

    public Result<Void> restock(RestockItemCommand cmd) {
        String ref = cmd.reference() != null ? cmd.reference() : "";
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("ProductId", cmd.productId())
                .greaterThanZero("Quantity", cmd.quantity())
                .maxLength("Reference", ref, 250)
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }
        return uow.inTransaction(() -> {
            Optional<StockItem> opt = stockRepo.getByProductId(cmd.productId());
            if (opt.isEmpty()) {
                return Result.failure(InventoryErrors.stockItemNotFound(cmd.productId()));
            }
            StockItem item = opt.get();
            Result<StockMovement> res = item.restock(cmd.quantity(), ref, clock.utcNow());
            if (res.isFailure()) {
                return Result.failure(res.error());
            }
            stockRepo.updateStockItem(item);
            stockRepo.insertMovement(res.value());
            return Result.success();
        });
    }

    public Result<Void> adjust(AdjustStockCommand cmd) {
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("ProductId", cmd.productId())
                .notBlank("Reason", cmd.reason()).maxLength("Reason", cmd.reason(), 250)
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }
        return uow.inTransaction(() -> {
            Optional<StockItem> opt = stockRepo.getByProductId(cmd.productId());
            if (opt.isEmpty()) {
                return Result.failure(InventoryErrors.stockItemNotFound(cmd.productId()));
            }
            StockItem item = opt.get();
            Result<StockMovement> res = item.adjust(cmd.quantityDelta(), cmd.reorderThreshold(), cmd.reason(), clock.utcNow());
            if (res.isFailure()) {
                return Result.failure(res.error());
            }
            stockRepo.updateStockItem(item);
            stockRepo.insertMovement(res.value());
            return Result.success();
        });
    }

    public Result<Void> reserveOrderStock(ReserveOrderStockCommand cmd) {
        return uow.inTransaction(() -> {
            if (stockRepo.getReservationByOrderId(cmd.orderId()).isPresent()) {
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
                stockRepo.insertReservation(rejected);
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
                    cmd.orderId(), cmd.orderNumber(), cmd.recipientName(),
                    cmd.shippingStreet(), cmd.shippingCity(), cmd.shippingCountry(), cmd.shippingPostalCode(),
                    snapshots, now);
            stockRepo.insertReservation(reserved);
            return Result.success();
        });
    }

    public Result<Void> releaseOrderStock(ReleaseOrderStockCommand cmd) {
        return uow.inTransaction(() -> {
            Optional<StockReservation> opt = stockRepo.getReservationByOrderId(cmd.orderId());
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
            stockRepo.updateReservation(resv);
            return Result.success();
        });
    }

    public Result<Void> commitDispatchedStock(CommitDispatchedStockCommand cmd) {
        return uow.inTransaction(() -> {
            Optional<StockReservation> opt = stockRepo.getReservationByOrderId(cmd.orderId());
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
            stockRepo.updateReservation(resv);
            return Result.success();
        });
    }

    public Result<Void> markDiscontinued(MarkStockDiscontinuedCommand cmd) {
        return uow.inTransaction(() -> {
            Optional<StockItem> opt = stockRepo.getByProductId(cmd.productId());
            if (opt.isEmpty()) {
                return Result.success();
            }
            StockItem item = opt.get();
            item.markDiscontinued(clock.utcNow());
            stockRepo.updateStockItem(item);
            return Result.success();
        });
    }

    public Result<List<StockItemResponse>> getStockItems(boolean lowStockOnly) {
        return Result.success(readQueries.findStockItems(lowStockOnly));
    }

    public Result<StockItemResponse> getStockByProduct(UUID productId) {
        return readQueries.findStockByProductId(productId)
                .map(Result::success)
                .orElseGet(() -> Result.failure(InventoryErrors.stockItemNotFound(productId)));
    }

    public Result<List<StockMovementResponse>> getMovements(UUID productId, int limit) {
        return Result.success(readQueries.findMovements(productId, Math.clamp(limit, 1, 200)));
    }
}
