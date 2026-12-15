import type { IIntegrationEvent } from "../../../common/event-bus/events.js";

/**
 * Tells Orders and Inventory that Shipments accepted an order's cancellation: no shipment for the order was or will
 * be picked, so the order is cancelled and its reserved stock can be released.
 */
export interface OrderCancellationAcceptedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "OrderCancellationAcceptedIntegrationEvent";
  readonly orderId: string;
  readonly orderNumber: string;
}

export function createOrderCancellationAcceptedIntegrationEvent(params: {
  id: string;
  occurredOnUtc: Date;
  orderId: string;
  orderNumber: string;
}): OrderCancellationAcceptedIntegrationEvent {
  return {
    id: params.id,
    eventTypeName: "OrderCancellationAcceptedIntegrationEvent",
    occurredOnUtc: params.occurredOnUtc,
    orderId: params.orderId,
    orderNumber: params.orderNumber,
  };
}
