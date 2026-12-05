package io.orbit.modules.inventory.features;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.catalog.contracts.ProductPublishedIntegrationEvent;
import io.orbit.modules.inventory.database.InventoryDb;
import io.orbit.modules.inventory.database.StockRepository;
import io.orbit.modules.inventory.domain.stock.StockItem;
import java.util.UUID;
import java.util.function.Function;

/** The ProvisionStockItem use case: its request types, handler, endpoint and event handlers. */
public final class ProvisionStockItem {
    private ProvisionStockItem() {
    }

    public static final class ProductPublishedIntegrationEventHandler
            implements IIntegrationEventHandler<ProductPublishedIntegrationEvent> {
        private final Function<ProvisionStockItemCommand, Result<Void>> handler;

        public ProductPublishedIntegrationEventHandler(Function<ProvisionStockItemCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<ProductPublishedIntegrationEvent> eventType() {
            return ProductPublishedIntegrationEvent.class;
        }

        @Override
        public void handle(ProductPublishedIntegrationEvent ev) {
            Result<Void> r = handler.apply(new ProvisionStockItemCommand(
                    ev.productId(), ev.sku(), ev.name(), ev.initialStockQuantity(), ev.reorderThreshold()));
            if (r.isFailure()) {
                throw new OrbitException("ProvisionStockItemCommand", r.error());
            }
        }
    }

    public static record ProvisionStockItemCommand(
            UUID productId,
            String sku,
            String productName,
            int initialQuantity,
            int reorderThreshold) implements ICommand<Void> {
    }

    public static final class ProvisionStockItemCommandHandler {
        private final StockRepository stockRepo;
        private final IDateTimeProvider clock;
        private final InventoryDb uow;

        public ProvisionStockItemCommandHandler(
                StockRepository stockRepo,
                IDateTimeProvider clock,
                InventoryDb uow) {
            this.stockRepo = stockRepo;
            this.clock = clock;
            this.uow = uow;
        }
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
}
