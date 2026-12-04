import type { DomainEventHandler, IEventBus } from "../../../../../common/application/index.js";
import type { OrderPlacedDomainEvent } from "../../../domain/index.js";
import { createOrderPlacedIntegrationEvent } from "../../../integration-events/index.js";

export function createOrderPlacedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<OrderPlacedDomainEvent> {
  return {
    handlerName: "Orders.OrderPlacedDomainEventHandler",
    eventType: "Orders.OrderPlacedDomainEvent",
    async handle(domainEvent: OrderPlacedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createOrderPlacedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          orderId: domainEvent.orderId,
          orderNumber: domainEvent.orderNumber,
          customerId: domainEvent.customerId,
          customerName: domainEvent.customerName,
          customerEmail: domainEvent.customerEmail,
          shippingStreet: domainEvent.shippingStreet,
          shippingCity: domainEvent.shippingCity,
          shippingCountry: domainEvent.shippingCountry,
          shippingPostalCode: domainEvent.shippingPostalCode,
          items: domainEvent.items.map((i) => ({
            productId: i.productId,
            sku: i.sku,
            productName: i.productName,
            quantity: i.quantity,
            unitPrice: i.unitPrice,
          })),
        }),
      );
    },
  };
}
