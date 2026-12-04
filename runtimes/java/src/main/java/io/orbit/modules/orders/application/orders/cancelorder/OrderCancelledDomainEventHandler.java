package io.orbit.modules.orders.application.orders.cancelorder;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.modules.orders.domain.orders.OrderCancelledDomainEvent;
import io.orbit.modules.orders.integrationevents.OrderCancelledIntegrationEvent;

public final class OrderCancelledDomainEventHandler implements IDomainEventHandler<OrderCancelledDomainEvent> {
    private final IEventBus eventBus;

    public OrderCancelledDomainEventHandler(IEventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public Class<OrderCancelledDomainEvent> eventType() {
        return OrderCancelledDomainEvent.class;
    }

    @Override
    public void handle(OrderCancelledDomainEvent ev) {
        eventBus.publish(new OrderCancelledIntegrationEvent(
                ev.id(), ev.occurredOnUtc(), ev.orderId(), ev.orderNumber(), ev.reason()));
    }
}
