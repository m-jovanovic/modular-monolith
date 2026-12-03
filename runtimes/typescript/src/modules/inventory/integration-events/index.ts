import type { IIntegrationEvent } from "../../../common/application/index.js";

export interface ReservedOrderLineContract {
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly quantity: number;
}

export interface OrderStockReservedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "OrderStockReservedIntegrationEvent";
  readonly orderId: string;
  readonly orderNumber: string;
  readonly recipientName: string;
  readonly shippingStreet: string;
  readonly shippingCity: string;
  readonly shippingCountry: string;
  readonly shippingPostalCode: string;
  readonly reservedItems: readonly ReservedOrderLineContract[];
}

export function createOrderStockReservedIntegrationEvent(params: {
  id: string;
  occurredOnUtc: Date;
  orderId: string;
  orderNumber: string;
  recipientName: string;
  shippingStreet: string;
  shippingCity: string;
  shippingCountry: string;
  shippingPostalCode: string;
  reservedItems: readonly ReservedOrderLineContract[];
}): OrderStockReservedIntegrationEvent {
  return {
    id: params.id,
    eventTypeName: "OrderStockReservedIntegrationEvent",
    occurredOnUtc: params.occurredOnUtc,
    orderId: params.orderId,
    orderNumber: params.orderNumber,
    recipientName: params.recipientName,
    shippingStreet: params.shippingStreet,
    shippingCity: params.shippingCity,
    shippingCountry: params.shippingCountry,
    shippingPostalCode: params.shippingPostalCode,
    reservedItems: params.reservedItems,
  };
}

export interface OrderStockRejectedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "OrderStockRejectedIntegrationEvent";
  readonly orderId: string;
  readonly orderNumber: string;
  readonly reason: string;
}

export function createOrderStockRejectedIntegrationEvent(params: {
  id: string;
  occurredOnUtc: Date;
  orderId: string;
  orderNumber: string;
  reason: string;
}): OrderStockRejectedIntegrationEvent {
  return {
    id: params.id,
    eventTypeName: "OrderStockRejectedIntegrationEvent",
    occurredOnUtc: params.occurredOnUtc,
    orderId: params.orderId,
    orderNumber: params.orderNumber,
    reason: params.reason,
  };
}

export interface LowStockDetectedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "LowStockDetectedIntegrationEvent";
  readonly productId: string;
  readonly sku: string;
  readonly productName: string;
  readonly availableQuantity: number;
  readonly reorderThreshold: number;
}

export function createLowStockDetectedIntegrationEvent(params: {
  id: string;
  occurredOnUtc: Date;
  productId: string;
  sku: string;
  productName: string;
  availableQuantity: number;
  reorderThreshold: number;
}): LowStockDetectedIntegrationEvent {
  return {
    id: params.id,
    eventTypeName: "LowStockDetectedIntegrationEvent",
    occurredOnUtc: params.occurredOnUtc,
    productId: params.productId,
    sku: params.sku,
    productName: params.productName,
    availableQuantity: params.availableQuantity,
    reorderThreshold: params.reorderThreshold,
  };
}
