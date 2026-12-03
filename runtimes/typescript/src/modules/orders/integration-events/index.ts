import type { IIntegrationEvent } from "../../../common/application/index.js";

export interface OrderLineItemContract {
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
  readonly unitPrice: number;
}

export interface OrderPlacedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "OrderPlacedIntegrationEvent";
  readonly orderId: string;
  readonly orderNumber: string;
  readonly customerId: string;
  readonly customerName: string;
  readonly customerEmail: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly items: readonly OrderLineItemContract[];
}

export function createOrderPlacedIntegrationEvent(params: {
  id: string;
  occurredOnUtc: Date;
  orderId: string;
  orderNumber: string;
  customerId: string;
  customerName: string;
  customerEmail: string;
  shippingStreet: string;
  shippingCity: string;
  shippingCountry: string;
  shippingPostalCode: string;
  items: readonly OrderLineItemContract[];
}): OrderPlacedIntegrationEvent {
  return {
    id: params.id,
    eventTypeName: "OrderPlacedIntegrationEvent",
    occurredOnUtc: params.occurredOnUtc,
    orderId: params.orderId,
    orderNumber: params.orderNumber,
    customerId: params.customerId,
    customerName: params.customerName,
    customerEmail: params.customerEmail,
    shippingStreet: params.shippingStreet,
    shippingCity: params.shippingCity,
    shippingCountry: params.shippingCountry,
    shippingPostalCode: params.shippingPostalCode,
    items: params.items,
  };
}

export interface OrderCancelledIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "OrderCancelledIntegrationEvent";
  readonly orderId: string;
  readonly orderNumber: string;
  readonly reason: string;
}

export function createOrderCancelledIntegrationEvent(params: {
  id: string;
  occurredOnUtc: Date;
  orderId: string;
  orderNumber: string;
  reason: string;
}): OrderCancelledIntegrationEvent {
  return {
    id: params.id,
    eventTypeName: "OrderCancelledIntegrationEvent",
    occurredOnUtc: params.occurredOnUtc,
    orderId: params.orderId,
    orderNumber: params.orderNumber,
    reason: params.reason,
  };
}
