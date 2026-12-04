package io.orbit.modules.inventory.application.reservations.reserveorderstock;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.modules.inventory.domain.reservations.OrderStockReservedDomainEvent;
import io.orbit.modules.inventory.integrationevents.OrderStockReservedIntegrationEvent;
import io.orbit.modules.inventory.integrationevents.ReservedOrderLineContract;
import java.util.List;

public final class OrderStockReservedDomainEventHandler implements IDomainEventHandler<OrderStockReservedDomainEvent> {
    private final IEventBus eventBus;

    public OrderStockReservedDomainEventHandler(IEventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public Class<OrderStockReservedDomainEvent> eventType() {
        return OrderStockReservedDomainEvent.class;
    }

    @Override
    public void handle(OrderStockReservedDomainEvent ev) {
        List<ReservedOrderLineContract> lines = ev.reservedItems().stream()
                .map(i -> new ReservedOrderLineContract(i.productId(), i.sku(), i.productName(), i.quantity()))
                .toList();
        eventBus.publish(new OrderStockReservedIntegrationEvent(
                ev.id(), ev.occurredOnUtc(), ev.orderId(), ev.customerId(), ev.orderNumber(), ev.recipientName(),
                ev.shippingStreet(), ev.shippingCity(), ev.shippingCountry(), ev.shippingPostalCode(), lines));
    }
}
