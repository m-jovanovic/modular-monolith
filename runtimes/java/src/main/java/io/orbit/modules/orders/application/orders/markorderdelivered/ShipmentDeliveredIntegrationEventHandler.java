package io.orbit.modules.orders.application.orders.markorderdelivered;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.shipments.integrationevents.ShipmentDeliveredIntegrationEvent;

public final class ShipmentDeliveredIntegrationEventHandler
        implements IIntegrationEventHandler<ShipmentDeliveredIntegrationEvent> {
    private final ICommandHandler<MarkOrderDeliveredCommand, Void> handler;

    public ShipmentDeliveredIntegrationEventHandler(ICommandHandler<MarkOrderDeliveredCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<ShipmentDeliveredIntegrationEvent> eventType() {
        return ShipmentDeliveredIntegrationEvent.class;
    }

    @Override
    public void handle(ShipmentDeliveredIntegrationEvent ev) {
        Result<Void> r = handler.handle(new MarkOrderDeliveredCommand(ev.orderId()));
        if (r.isFailure()) {
            throw new OrbitException("MarkOrderDeliveredCommand", r.error());
        }
    }
}
