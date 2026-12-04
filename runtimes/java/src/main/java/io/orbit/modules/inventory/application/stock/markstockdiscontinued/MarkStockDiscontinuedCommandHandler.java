package io.orbit.modules.inventory.application.stock.markstockdiscontinued;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.domain.abstractions.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.stock.IStockRepository;
import io.orbit.modules.inventory.domain.stock.StockItem;
import java.util.Optional;

public final class MarkStockDiscontinuedCommandHandler implements ICommandHandler<MarkStockDiscontinuedCommand, Void> {
    private final IStockRepository stockRepo;
    private final IDateTimeProvider clock;
    private final IInventoryUnitOfWork uow;

    public MarkStockDiscontinuedCommandHandler(
            IStockRepository stockRepo,
            IDateTimeProvider clock,
            IInventoryUnitOfWork uow) {
        this.stockRepo = stockRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<Void> handle(MarkStockDiscontinuedCommand cmd) {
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
}
