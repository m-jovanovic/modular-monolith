package io.orbit.modules.inventory.application.reservations.releaseorderstock;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.integrationevents.OrderCancelledIntegrationEvent;

public final class OrderCancelledIntegrationEventHandler
        implements IIntegrationEventHandler<OrderCancelledIntegrationEvent> {
    private final ICommandHandler<ReleaseOrderStockCommand, Void> handler;

    public OrderCancelledIntegrationEventHandler(ICommandHandler<ReleaseOrderStockCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<OrderCancelledIntegrationEvent> eventType() {
        return OrderCancelledIntegrationEvent.class;
    }

    @Override
    public void handle(OrderCancelledIntegrationEvent ev) {
        Result<Void> r = handler.handle(new ReleaseOrderStockCommand(ev.orderId(), ev.orderNumber()));
        if (r.isFailure()) {
            throw new OrbitException("ReleaseOrderStockCommand", r.error());
        }
    }
}
