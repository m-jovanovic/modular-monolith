import type { IIntegrationEvent } from "../../../common/event-bus/events.js";

export interface ProductDiscontinuedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "ProductDiscontinuedIntegrationEvent";
  readonly productId: string;
  readonly sku: string;
}

export function createProductDiscontinuedIntegrationEvent(params: Omit<ProductDiscontinuedIntegrationEvent, "eventTypeName">): ProductDiscontinuedIntegrationEvent {
  return { ...params, eventTypeName: "ProductDiscontinuedIntegrationEvent" };
}
