package io.orbit.modules.inventory.application.stock.provisionstockitem;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.catalog.integrationevents.ProductPublishedIntegrationEvent;

public final class ProductPublishedIntegrationEventHandler
        implements IIntegrationEventHandler<ProductPublishedIntegrationEvent> {
    private final ICommandHandler<ProvisionStockItemCommand, Void> handler;

    public ProductPublishedIntegrationEventHandler(ICommandHandler<ProvisionStockItemCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<ProductPublishedIntegrationEvent> eventType() {
        return ProductPublishedIntegrationEvent.class;
    }

    @Override
    public void handle(ProductPublishedIntegrationEvent ev) {
        Result<Void> r = handler.handle(new ProvisionStockItemCommand(
                ev.productId(), ev.sku(), ev.name(), ev.initialStockQuantity(), ev.reorderThreshold()));
        if (r.isFailure()) {
            throw new OrbitException("ProvisionStockItemCommand", r.error());
        }
    }
}
