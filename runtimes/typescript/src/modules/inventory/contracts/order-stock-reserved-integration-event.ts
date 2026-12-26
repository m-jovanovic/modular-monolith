import type { IIntegrationEvent } from "../../../common/event-bus/events.js";
import type { ReservedOrderLineContract } from "./reserved-order-line-contract.js";

export interface OrderStockReservedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "OrderStockReservedIntegrationEvent";
  readonly customerId?: string | null;
  readonly orderId: string;
  readonly orderNumber: string;
  readonly recipientName: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly reservedItems: readonly ReservedOrderLineContract[];
}

export function createOrderStockReservedIntegrationEvent(params: Omit<OrderStockReservedIntegrationEvent, "eventTypeName">): OrderStockReservedIntegrationEvent {
  return { ...params, customerId: params.customerId ?? null, eventTypeName: "OrderStockReservedIntegrationEvent" };
}
