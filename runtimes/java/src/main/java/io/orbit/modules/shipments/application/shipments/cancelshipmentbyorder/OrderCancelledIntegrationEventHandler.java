package io.orbit.modules.shipments.application.shipments.cancelshipmentbyorder;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.integrationevents.OrderCancelledIntegrationEvent;

public final class OrderCancelledIntegrationEventHandler
        implements IIntegrationEventHandler<OrderCancelledIntegrationEvent> {
    private final ICommandHandler<CancelShipmentByOrderCommand, Void> handler;

    public OrderCancelledIntegrationEventHandler(ICommandHandler<CancelShipmentByOrderCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<OrderCancelledIntegrationEvent> eventType() {
        return OrderCancelledIntegrationEvent.class;
    }

    @Override
    public void handle(OrderCancelledIntegrationEvent ev) {
        Result<Void> r = handler.handle(new CancelShipmentByOrderCommand(ev.orderId()));
        if (r.isFailure()) {
            throw new OrbitException("CancelShipmentByOrderCommand", r.error());
        }
    }
}
