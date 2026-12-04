package io.orbit.modules.orders.application.orders.placeorder;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.modules.orders.domain.orders.OrderPlacedDomainEvent;
import io.orbit.modules.orders.integrationevents.OrderLineItemContract;
import io.orbit.modules.orders.integrationevents.OrderPlacedIntegrationEvent;
import java.util.List;

public final class OrderPlacedDomainEventHandler implements IDomainEventHandler<OrderPlacedDomainEvent> {
    private final IEventBus eventBus;

    public OrderPlacedDomainEventHandler(IEventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public Class<OrderPlacedDomainEvent> eventType() {
        return OrderPlacedDomainEvent.class;
    }

    @Override
    public void handle(OrderPlacedDomainEvent ev) {
        List<OrderLineItemContract> items = ev.items().stream()
                .map(i -> new OrderLineItemContract(
                        i.productId(), i.sku(), i.productName(), i.quantity(), i.unitPrice()))
                .toList();
        eventBus.publish(new OrderPlacedIntegrationEvent(
                ev.id(), ev.occurredOnUtc(), ev.orderId(), ev.orderNumber(),
                ev.customerId(), ev.customerName(), ev.recipientName(), ev.customerEmail(),
                ev.shippingStreet(), ev.shippingCity(), ev.shippingCountry(), ev.shippingPostalCode(),
                items));
    }
}
