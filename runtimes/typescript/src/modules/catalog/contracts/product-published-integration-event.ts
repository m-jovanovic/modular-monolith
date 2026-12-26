import type { MoneyValue } from "../../../common/domain/index.js";
import type { IIntegrationEvent } from "../../../common/event-bus/events.js";

export interface ProductPublishedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "ProductPublishedIntegrationEvent";
  readonly productId: string;
  readonly sku: string;
  readonly name: string;
  readonly unitPrice: MoneyValue;
  readonly currency: string;
}

export function createProductPublishedIntegrationEvent(params: Omit<ProductPublishedIntegrationEvent, "eventTypeName">): ProductPublishedIntegrationEvent {
  return { ...params, eventTypeName: "ProductPublishedIntegrationEvent" };
}
