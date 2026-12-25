import type { IIntegrationEvent } from "../../../common/event-bus/events.js";

export interface OrderCancelledIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "OrderCancelledIntegrationEvent";
  readonly orderId: string;
  readonly orderNumber: string;
  readonly reason: string;
}

export function createOrderCancelledIntegrationEvent(params: Omit<OrderCancelledIntegrationEvent, "eventTypeName">): OrderCancelledIntegrationEvent {
  return { ...params, eventTypeName: "OrderCancelledIntegrationEvent" };
}
