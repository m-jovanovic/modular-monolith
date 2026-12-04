package io.orbit.modules.orders.application.orders.rejectorderstock;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.integrationevents.OrderStockRejectedIntegrationEvent;

public final class OrderStockRejectedIntegrationEventHandler
        implements IIntegrationEventHandler<OrderStockRejectedIntegrationEvent> {
    private final ICommandHandler<RejectOrderStockCommand, Void> handler;

    public OrderStockRejectedIntegrationEventHandler(ICommandHandler<RejectOrderStockCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<OrderStockRejectedIntegrationEvent> eventType() {
        return OrderStockRejectedIntegrationEvent.class;
    }

    @Override
    public void handle(OrderStockRejectedIntegrationEvent ev) {
        Result<Void> r = handler.handle(new RejectOrderStockCommand(ev.orderId(), ev.reason()));
        if (r.isFailure()) {
            throw new OrbitException("RejectOrderStockCommand", r.error());
        }
    }
}
