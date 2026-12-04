package io.orbit.modules.orders.application.orders.confirmorderstock;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.integrationevents.OrderStockReservedIntegrationEvent;

public final class OrderStockReservedIntegrationEventHandler
        implements IIntegrationEventHandler<OrderStockReservedIntegrationEvent> {
    private final ICommandHandler<ConfirmOrderStockCommand, Void> handler;

    public OrderStockReservedIntegrationEventHandler(ICommandHandler<ConfirmOrderStockCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<OrderStockReservedIntegrationEvent> eventType() {
        return OrderStockReservedIntegrationEvent.class;
    }

    @Override
    public void handle(OrderStockReservedIntegrationEvent ev) {
        Result<Void> r = handler.handle(new ConfirmOrderStockCommand(ev.orderId()));
        if (r.isFailure()) {
            throw new OrbitException("ConfirmOrderStockCommand", r.error());
        }
    }
}
