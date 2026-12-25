import type { IIntegrationEvent } from "../../../common/event-bus/events.js";

export interface OrderStockRejectedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "OrderStockRejectedIntegrationEvent";
  readonly orderId: string;
  readonly orderNumber: string;
  readonly reason: string;
}

export function createOrderStockRejectedIntegrationEvent(params: Omit<OrderStockRejectedIntegrationEvent, "eventTypeName">): OrderStockRejectedIntegrationEvent {
  return { ...params, eventTypeName: "OrderStockRejectedIntegrationEvent" };
}
