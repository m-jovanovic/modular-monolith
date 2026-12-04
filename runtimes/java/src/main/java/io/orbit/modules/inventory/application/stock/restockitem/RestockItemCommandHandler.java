package io.orbit.modules.inventory.application.stock.restockitem;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.inventory.domain.abstractions.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.stock.IStockRepository;
import io.orbit.modules.inventory.domain.stock.InventoryErrors;
import io.orbit.modules.inventory.domain.stock.StockItem;
import io.orbit.modules.inventory.domain.stock.StockMovement;
import java.util.Optional;

public final class RestockItemCommandHandler implements ICommandHandler<RestockItemCommand, Void> {
    private final IStockRepository stockRepo;
    private final IDateTimeProvider clock;
    private final IInventoryUnitOfWork uow;

    public RestockItemCommandHandler(
            IStockRepository stockRepo,
            IDateTimeProvider clock,
            IInventoryUnitOfWork uow) {
        this.stockRepo = stockRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<Void> handle(RestockItemCommand cmd) {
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
}
