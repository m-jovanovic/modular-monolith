package io.orbit.modules.inventory.application.stock.provisionstockitem;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.domain.abstractions.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.stock.IStockRepository;
import io.orbit.modules.inventory.domain.stock.StockItem;

public final class ProvisionStockItemCommandHandler implements ICommandHandler<ProvisionStockItemCommand, Void> {
    private final IStockRepository stockRepo;
    private final IDateTimeProvider clock;
    private final IInventoryUnitOfWork uow;

    public ProvisionStockItemCommandHandler(
            IStockRepository stockRepo,
            IDateTimeProvider clock,
            IInventoryUnitOfWork uow) {
        this.stockRepo = stockRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<Void> handle(ProvisionStockItemCommand cmd) {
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
}
