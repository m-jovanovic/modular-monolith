package io.orbit.modules.inventory.application.reservations.reserveorderstock;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.modules.inventory.domain.reservations.OrderStockRejectedDomainEvent;
import io.orbit.modules.inventory.integrationevents.OrderStockRejectedIntegrationEvent;

public final class OrderStockRejectedDomainEventHandler implements IDomainEventHandler<OrderStockRejectedDomainEvent> {
    private final IEventBus eventBus;

    public OrderStockRejectedDomainEventHandler(IEventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public Class<OrderStockRejectedDomainEvent> eventType() {
        return OrderStockRejectedDomainEvent.class;
    }

    @Override
    public void handle(OrderStockRejectedDomainEvent ev) {
        eventBus.publish(new OrderStockRejectedIntegrationEvent(
                ev.id(), ev.occurredOnUtc(), ev.orderId(), ev.orderNumber(), ev.reason()));
    }
}
