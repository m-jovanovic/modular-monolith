package io.orbit.modules.catalog.application.products.updateproductprice;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.modules.catalog.domain.products.ProductPriceUpdatedDomainEvent;
import io.orbit.modules.catalog.integrationevents.ProductPriceUpdatedIntegrationEvent;

public final class ProductPriceUpdatedDomainEventHandler
        implements IDomainEventHandler<ProductPriceUpdatedDomainEvent> {
    private final IEventBus eventBus;

    public ProductPriceUpdatedDomainEventHandler(IEventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public Class<ProductPriceUpdatedDomainEvent> eventType() {
        return ProductPriceUpdatedDomainEvent.class;
    }

    @Override
    public void handle(ProductPriceUpdatedDomainEvent ev) {
        eventBus.publish(new ProductPriceUpdatedIntegrationEvent(
                ev.id(),
                ev.occurredOnUtc(),
                ev.productId(),
                ev.sku(),
                ev.previousUnitPrice(),
                ev.newUnitPrice(),
                ev.currency()));
    }
}
