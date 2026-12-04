package io.orbit.modules.catalog.application.products.publishproduct;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.modules.catalog.domain.products.ProductPublishedDomainEvent;
import io.orbit.modules.catalog.integrationevents.ProductPublishedIntegrationEvent;

public final class ProductPublishedDomainEventHandler implements IDomainEventHandler<ProductPublishedDomainEvent> {
    private final IEventBus eventBus;

    public ProductPublishedDomainEventHandler(IEventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public Class<ProductPublishedDomainEvent> eventType() {
        return ProductPublishedDomainEvent.class;
    }

    @Override
    public void handle(ProductPublishedDomainEvent ev) {
        eventBus.publish(new ProductPublishedIntegrationEvent(
                ev.id(),
                ev.occurredOnUtc(),
                ev.productId(),
                ev.sku(),
                ev.name(),
                ev.unitPrice(),
                ev.currency(),
                ev.initialStockQuantity(),
                ev.reorderThreshold()));
    }
}
