import type { IIntegrationEvent } from "../../../common/event-bus/events.js";
import type { OrderLineItemContract } from "./order-line-item-contract.js";

export interface OrderPlacedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "OrderPlacedIntegrationEvent";
  readonly orderId: string;
  readonly orderNumber: string;
  readonly customerId: string;
  readonly customerName: string;
  readonly recipientName?: string | null;
  readonly customerEmail: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly items: readonly OrderLineItemContract[];
}

export function createOrderPlacedIntegrationEvent(params: Omit<OrderPlacedIntegrationEvent, "eventTypeName">): OrderPlacedIntegrationEvent {
  return { ...params, recipientName: params.recipientName ?? params.customerName, eventTypeName: "OrderPlacedIntegrationEvent" };
}
