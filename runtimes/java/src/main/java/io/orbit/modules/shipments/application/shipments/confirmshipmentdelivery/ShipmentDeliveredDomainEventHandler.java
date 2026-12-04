package io.orbit.modules.shipments.application.shipments.confirmshipmentdelivery;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.modules.shipments.domain.shipments.ShipmentDeliveredDomainEvent;
import io.orbit.modules.shipments.integrationevents.ShipmentDeliveredIntegrationEvent;

public final class ShipmentDeliveredDomainEventHandler implements IDomainEventHandler<ShipmentDeliveredDomainEvent> {
    private final IEventBus eventBus;

    public ShipmentDeliveredDomainEventHandler(IEventBus eventBus) {
        this.eventBus = eventBus;
    }

    @Override
    public Class<ShipmentDeliveredDomainEvent> eventType() {
        return ShipmentDeliveredDomainEvent.class;
    }

    @Override
    public void handle(ShipmentDeliveredDomainEvent ev) {
        eventBus.publish(new ShipmentDeliveredIntegrationEvent(
                ev.id(), ev.occurredOnUtc(), ev.shipmentId(), ev.shipmentNumber(),
                ev.orderId(), ev.deliveredAtUtc()));
    }
}
