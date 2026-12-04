package io.orbit.modules.inventory.application.reservations.commitdispatchedstock;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.shipments.integrationevents.ShipmentDispatchedIntegrationEvent;

public final class ShipmentDispatchedIntegrationEventHandler
        implements IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
    private final ICommandHandler<CommitDispatchedStockCommand, Void> handler;

    public ShipmentDispatchedIntegrationEventHandler(ICommandHandler<CommitDispatchedStockCommand, Void> handler) {
        this.handler = handler;
    }

    @Override
    public Class<ShipmentDispatchedIntegrationEvent> eventType() {
        return ShipmentDispatchedIntegrationEvent.class;
    }

    @Override
    public void handle(ShipmentDispatchedIntegrationEvent ev) {
        Result<Void> r = handler.handle(new CommitDispatchedStockCommand(ev.orderId(), ev.shipmentNumber()));
        if (r.isFailure()) {
            throw new OrbitException("CommitDispatchedStockCommand", r.error());
        }
    }
}
