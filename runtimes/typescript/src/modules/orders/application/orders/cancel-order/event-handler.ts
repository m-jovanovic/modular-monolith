import type { DomainEventHandler, IEventBus } from "../../../../../common/application/index.js";
import type { OrderCancelledDomainEvent } from "../../../domain/index.js";
import { createOrderCancelledIntegrationEvent } from "../../../integration-events/index.js";

export function createOrderCancelledDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<OrderCancelledDomainEvent> {
  return {
    handlerName: "Orders.OrderCancelledDomainEventHandler",
    eventType: "Orders.OrderCancelledDomainEvent",
    async handle(domainEvent: OrderCancelledDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createOrderCancelledIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          orderId: domainEvent.orderId,
          orderNumber: domainEvent.orderNumber,
          reason: domainEvent.reason,
        }),
      );
    },
  };
}
