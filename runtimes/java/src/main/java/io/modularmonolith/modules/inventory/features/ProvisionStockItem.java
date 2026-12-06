package io.modularmonolith.modules.inventory.features;

import io.modularmonolith.common.AppException;
import io.modularmonolith.common.Clock;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.eventbus.IIntegrationEventHandler;
import io.modularmonolith.modules.catalog.contracts.ProductPublishedIntegrationEvent;
import io.modularmonolith.modules.inventory.database.InventoryDb;
import io.modularmonolith.modules.inventory.domain.stock.StockItem;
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
                throw new AppException("ProvisionStockItemCommand", r.error());
            }
        }
    }

    public static record ProvisionStockItemCommand(
            UUID productId,
            String sku,
            String productName,
            int initialQuantity,
            int reorderThreshold) {
    }

    public static final class ProvisionStockItemCommandHandler {
            private final Clock clock;
        private final InventoryDb uow;

        public ProvisionStockItemCommandHandler(Clock clock, InventoryDb uow) {
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(ProvisionStockItemCommand cmd) {
            return uow.inTransaction(() -> {
                if (uow.getByProductId(cmd.productId()).isPresent()) {
                    return Result.success();
                }
                StockItem.ProvisionedStock prov = StockItem.provision(
                        cmd.productId(), cmd.sku(), cmd.productName(), cmd.initialQuantity(), cmd.reorderThreshold(), clock.utcNow());
                uow.insertStockItem(prov.item());
                if (prov.initialMovement() != null) {
                    uow.insertMovement(prov.initialMovement());
                }
                return Result.success();
            });
        }
    }
}
