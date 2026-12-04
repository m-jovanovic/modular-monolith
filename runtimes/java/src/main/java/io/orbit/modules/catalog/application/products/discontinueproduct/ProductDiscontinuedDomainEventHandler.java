package io.orbit.modules.catalog.application.products.discontinueproduct;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.modules.catalog.domain.products.ProductDiscontinuedDomainEvent;
import io.orbit.modules.catalog.integrationevents.ProductDiscontinuedIntegrationEvent;

public final class ProductDiscontinuedDomainEventHandler
        implements IDomainEventHandler<ProductDiscontinuedDomainEvent> {
    private final IEventBus eventBus;

    public ProductDiscontinuedDomainEventHandler(IEventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public Class<ProductDiscontinuedDomainEvent> eventType() {
        return ProductDiscontinuedDomainEvent.class;
    }

    @Override
    public void handle(ProductDiscontinuedDomainEvent ev) {
        eventBus.publish(new ProductDiscontinuedIntegrationEvent(
                ev.id(),
                ev.occurredOnUtc(),
                ev.productId(),
                ev.sku()));
    }
}
