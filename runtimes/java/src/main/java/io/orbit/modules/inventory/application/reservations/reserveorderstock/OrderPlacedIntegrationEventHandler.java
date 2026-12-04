package io.orbit.modules.inventory.application.reservations.reserveorderstock;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.integrationevents.OrderPlacedIntegrationEvent;
import java.util.List;

public final class OrderPlacedIntegrationEventHandler
        implements IIntegrationEventHandler<OrderPlacedIntegrationEvent> {
    private final ICommandHandler<ReserveOrderStockCommand, Void> handler;

    public OrderPlacedIntegrationEventHandler(ICommandHandler<ReserveOrderStockCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<OrderPlacedIntegrationEvent> eventType() {
        return OrderPlacedIntegrationEvent.class;
    }

    @Override
    public void handle(OrderPlacedIntegrationEvent ev) {
        List<ReserveOrderStockLine> lines = ev.items().stream()
                .map(i -> new ReserveOrderStockLine(i.productId(), i.sku(), i.productName(), i.quantity()))
                .toList();
        Result<Void> r = handler.handle(new ReserveOrderStockCommand(
                ev.orderId(), ev.customerId(), ev.orderNumber(),
                ev.recipientName() == null ? ev.customerName() : ev.recipientName(),
                ev.shippingStreet(), ev.shippingCity(), ev.shippingCountry(), ev.shippingPostalCode(), lines));
        if (r.isFailure()) {
            throw new OrbitException("ReserveOrderStockCommand", r.error());
        }
    }
}
