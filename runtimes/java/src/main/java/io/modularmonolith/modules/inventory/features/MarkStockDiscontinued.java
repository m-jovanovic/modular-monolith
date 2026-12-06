package io.modularmonolith.modules.inventory.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IIntegrationEventHandler;
import io.modularmonolith.common.application.AppException;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.modules.catalog.contracts.ProductDiscontinuedIntegrationEvent;
import io.modularmonolith.modules.inventory.database.InventoryDb;
import io.modularmonolith.modules.inventory.database.StockRepository;
import io.modularmonolith.modules.inventory.domain.stock.StockItem;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** The MarkStockDiscontinued use case: its request types, handler, endpoint and event handlers. */
public final class MarkStockDiscontinued {
    private MarkStockDiscontinued() {
    }

    public static record MarkStockDiscontinuedCommand(UUID productId) implements ICommand<Void> {
    }

    public static final class MarkStockDiscontinuedCommandHandler {
        private final StockRepository stockRepo;
        private final IDateTimeProvider clock;
        private final InventoryDb uow;

        public MarkStockDiscontinuedCommandHandler(
                StockRepository stockRepo,
                IDateTimeProvider clock,
                InventoryDb uow) {
            this.stockRepo = stockRepo;
            this.clock = clock;
            this.uow = uow;
        }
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

    public static final class ProductDiscontinuedIntegrationEventHandler
            implements IIntegrationEventHandler<ProductDiscontinuedIntegrationEvent> {
        private final Function<MarkStockDiscontinuedCommand, Result<Void>> handler;

        public ProductDiscontinuedIntegrationEventHandler(Function<MarkStockDiscontinuedCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<ProductDiscontinuedIntegrationEvent> eventType() {
            return ProductDiscontinuedIntegrationEvent.class;
        }

        @Override
        public void handle(ProductDiscontinuedIntegrationEvent ev) {
            Result<Void> r = handler.apply(new MarkStockDiscontinuedCommand(ev.productId()));
            if (r.isFailure()) {
                throw new AppException("MarkStockDiscontinuedCommand", r.error());
            }
        }
    }
}
