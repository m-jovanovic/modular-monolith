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

export function createOrderCancellationAcceptedIntegrationEvent(params: Omit<OrderCancellationAcceptedIntegrationEvent, "eventTypeName">): OrderCancellationAcceptedIntegrationEvent {
  return { ...params, eventTypeName: "OrderCancellationAcceptedIntegrationEvent" };
}
