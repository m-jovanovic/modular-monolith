import type { DomainEventHandler, IEventBus } from "../../../../../common/application/index.js";
import type {
  OrderStockRejectedDomainEvent,
  OrderStockReservedDomainEvent,
} from "../../../domain/index.js";
import {
  createOrderStockRejectedIntegrationEvent,
  createOrderStockReservedIntegrationEvent,
} from "../../../integration-events/index.js";

export function createOrderStockReservedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<OrderStockReservedDomainEvent> {
  return {
    handlerName: "Inventory.OrderStockReservedDomainEventHandler",
    eventType: "Inventory.OrderStockReservedDomainEvent",
    async handle(domainEvent: OrderStockReservedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createOrderStockReservedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          customerId: domainEvent.customerId ?? null,
          orderId: domainEvent.orderId,
          orderNumber: domainEvent.orderNumber,
          recipientName: domainEvent.recipientName,
          shippingStreet: domainEvent.shippingStreet,
          shippingCity: domainEvent.shippingCity,
          shippingCountry: domainEvent.shippingCountry,
          shippingPostalCode: domainEvent.shippingPostalCode,
          reservedItems: domainEvent.reservedItems.map((i) => ({
            productId: i.productId,
            sku: i.sku,
            productName: i.productName,
            quantity: i.quantity,
          })),
        }),
      );
    },
  };
}

export function createOrderStockRejectedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<OrderStockRejectedDomainEvent> {
  return {
    handlerName: "Inventory.OrderStockRejectedDomainEventHandler",
    eventType: "Inventory.OrderStockRejectedDomainEvent",
    async handle(domainEvent: OrderStockRejectedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createOrderStockRejectedIntegrationEvent({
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
