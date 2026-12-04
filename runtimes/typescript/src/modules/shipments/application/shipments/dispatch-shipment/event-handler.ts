import type { DomainEventHandler, IEventBus } from "../../../../../common/application/index.js";
import type { ShipmentDispatchedDomainEvent } from "../../../domain/index.js";
import { createShipmentDispatchedIntegrationEvent } from "../../../integration-events/index.js";

export function createShipmentDispatchedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ShipmentDispatchedDomainEvent> {
  return {
    handlerName: "Shipments.ShipmentDispatchedDomainEventHandler",
    eventType: "Shipments.ShipmentDispatchedDomainEvent",
    async handle(domainEvent: ShipmentDispatchedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createShipmentDispatchedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          shipmentId: domainEvent.shipmentId,
          shipmentNumber: domainEvent.shipmentNumber,
          orderId: domainEvent.orderId,
          carrier: domainEvent.carrier,
          trackingCode: domainEvent.trackingCode,
        }),
      );
    },
  };
}
