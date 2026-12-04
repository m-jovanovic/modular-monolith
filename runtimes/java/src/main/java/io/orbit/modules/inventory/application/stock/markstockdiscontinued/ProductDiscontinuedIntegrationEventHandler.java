package io.orbit.modules.inventory.application.stock.markstockdiscontinued;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.catalog.integrationevents.ProductDiscontinuedIntegrationEvent;

public final class ProductDiscontinuedIntegrationEventHandler
        implements IIntegrationEventHandler<ProductDiscontinuedIntegrationEvent> {
    private final ICommandHandler<MarkStockDiscontinuedCommand, Void> handler;

    public ProductDiscontinuedIntegrationEventHandler(ICommandHandler<MarkStockDiscontinuedCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<ProductDiscontinuedIntegrationEvent> eventType() {
        return ProductDiscontinuedIntegrationEvent.class;
    }

    @Override
    public void handle(ProductDiscontinuedIntegrationEvent ev) {
        Result<Void> r = handler.handle(new MarkStockDiscontinuedCommand(ev.productId()));
        if (r.isFailure()) {
            throw new OrbitException("MarkStockDiscontinuedCommand", r.error());
        }
    }
}
