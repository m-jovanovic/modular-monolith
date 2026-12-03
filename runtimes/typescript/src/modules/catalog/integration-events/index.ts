import type { IIntegrationEvent } from "../../../common/application/index.js";

export interface ProductPublishedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "ProductPublishedIntegrationEvent";
  readonly productId: string;
  readonly sku: string;
  readonly name: string;
  readonly unitPrice: number;
  readonly currency: string;
  readonly initialStockQuantity: number;
  readonly reorderThreshold: number;
}

export function createProductPublishedIntegrationEvent(params: {
  id: string;
  occurredOnUtc: Date;
  productId: string;
  sku: string;
  name: string;
  unitPrice: number;
  currency: string;
  initialStockQuantity: number;
  reorderThreshold: number;
}): ProductPublishedIntegrationEvent {
  return {
    id: params.id,
    eventTypeName: "ProductPublishedIntegrationEvent",
    occurredOnUtc: params.occurredOnUtc,
    productId: params.productId,
    sku: params.sku,
    name: params.name,
    unitPrice: params.unitPrice,
    currency: params.currency,
    initialStockQuantity: params.initialStockQuantity,
    reorderThreshold: params.reorderThreshold,
  };
}

export interface ProductPriceUpdatedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "ProductPriceUpdatedIntegrationEvent";
  readonly productId: string;
  readonly sku: string;
  readonly previousUnitPrice: number;
  readonly newUnitPrice: number;
  readonly currency: string;
}

export function createProductPriceUpdatedIntegrationEvent(params: {
  id: string;
  occurredOnUtc: Date;
  productId: string;
  sku: string;
  previousUnitPrice: number;
  newUnitPrice: number;
  currency: string;
}): ProductPriceUpdatedIntegrationEvent {
  return {
    id: params.id,
    eventTypeName: "ProductPriceUpdatedIntegrationEvent",
    occurredOnUtc: params.occurredOnUtc,
    productId: params.productId,
    sku: params.sku,
    previousUnitPrice: params.previousUnitPrice,
    newUnitPrice: params.newUnitPrice,
    currency: params.currency,
  };
}

export interface ProductDiscontinuedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "ProductDiscontinuedIntegrationEvent";
  readonly productId: string;
  readonly sku: string;
}

export function createProductDiscontinuedIntegrationEvent(params: {
  id: string;
  occurredOnUtc: Date;
  productId: string;
  sku: string;
}): ProductDiscontinuedIntegrationEvent {
  return {
    id: params.id,
    eventTypeName: "ProductDiscontinuedIntegrationEvent",
    occurredOnUtc: params.occurredOnUtc,
    productId: params.productId,
    sku: params.sku,
  };
}
