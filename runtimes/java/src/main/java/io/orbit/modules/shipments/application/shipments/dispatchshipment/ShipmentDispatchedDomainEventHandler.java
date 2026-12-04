package io.orbit.modules.shipments.application.shipments.dispatchshipment;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.modules.shipments.domain.shipments.ShipmentDispatchedDomainEvent;
import io.orbit.modules.shipments.integrationevents.ShipmentDispatchedIntegrationEvent;

public final class ShipmentDispatchedDomainEventHandler implements IDomainEventHandler<ShipmentDispatchedDomainEvent> {
    private final IEventBus eventBus;

    public ShipmentDispatchedDomainEventHandler(IEventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public Class<ShipmentDispatchedDomainEvent> eventType() {
        return ShipmentDispatchedDomainEvent.class;
    }

    @Override
    public void handle(ShipmentDispatchedDomainEvent ev) {
        eventBus.publish(new ShipmentDispatchedIntegrationEvent(
                ev.id(), ev.occurredOnUtc(), ev.shipmentId(), ev.shipmentNumber(),
                ev.orderId(), ev.carrier(), ev.trackingCode()));
    }
}
