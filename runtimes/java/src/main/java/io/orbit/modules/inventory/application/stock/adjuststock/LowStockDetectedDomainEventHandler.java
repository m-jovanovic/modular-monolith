package io.orbit.modules.inventory.application.stock.adjuststock;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.modules.inventory.domain.stock.LowStockDetectedDomainEvent;
import io.orbit.modules.inventory.integrationevents.LowStockDetectedIntegrationEvent;

public final class LowStockDetectedDomainEventHandler implements IDomainEventHandler<LowStockDetectedDomainEvent> {
    private final IEventBus eventBus;

    public LowStockDetectedDomainEventHandler(IEventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public Class<LowStockDetectedDomainEvent> eventType() {
        return LowStockDetectedDomainEvent.class;
    }

    @Override
    public void handle(LowStockDetectedDomainEvent ev) {
        eventBus.publish(new LowStockDetectedIntegrationEvent(
                ev.id(), ev.occurredOnUtc(), ev.productId(), ev.sku(), ev.productName(),
                ev.availableQuantity(), ev.reorderThreshold()));
    }
}
