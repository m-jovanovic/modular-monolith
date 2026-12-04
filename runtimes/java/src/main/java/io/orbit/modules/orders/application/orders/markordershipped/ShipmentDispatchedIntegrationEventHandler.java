package io.orbit.modules.orders.application.orders.markordershipped;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.shipments.integrationevents.ShipmentDispatchedIntegrationEvent;

public final class ShipmentDispatchedIntegrationEventHandler
        implements IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
    private final ICommandHandler<MarkOrderShippedCommand, Void> handler;

    public ShipmentDispatchedIntegrationEventHandler(ICommandHandler<MarkOrderShippedCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<ShipmentDispatchedIntegrationEvent> eventType() {
        return ShipmentDispatchedIntegrationEvent.class;
    }

    @Override
    public void handle(ShipmentDispatchedIntegrationEvent ev) {
        Result<Void> r = handler.handle(new MarkOrderShippedCommand(ev.orderId(), ev.carrier(), ev.trackingCode()));
        if (r.isFailure()) {
            throw new OrbitException("MarkOrderShippedCommand", r.error());
        }
    }
}
