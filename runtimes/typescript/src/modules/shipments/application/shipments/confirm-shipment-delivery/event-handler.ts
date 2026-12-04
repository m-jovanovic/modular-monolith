import type { DomainEventHandler, IEventBus } from "../../../../../common/application/index.js";
import type { ShipmentDeliveredDomainEvent } from "../../../domain/index.js";
import { createShipmentDeliveredIntegrationEvent } from "../../../integration-events/index.js";

export function createShipmentDeliveredDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ShipmentDeliveredDomainEvent> {
  return {
    handlerName: "Shipments.ShipmentDeliveredDomainEventHandler",
    eventType: "Shipments.ShipmentDeliveredDomainEvent",
    async handle(domainEvent: ShipmentDeliveredDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createShipmentDeliveredIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          shipmentId: domainEvent.shipmentId,
          shipmentNumber: domainEvent.shipmentNumber,
          orderId: domainEvent.orderId,
          deliveredAtUtc: domainEvent.deliveredAtUtc,
        }),
      );
    },
  };
}
