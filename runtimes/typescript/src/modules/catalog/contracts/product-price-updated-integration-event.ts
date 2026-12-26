import type { MoneyValue } from "../../../common/domain/index.js";
import type { IIntegrationEvent } from "../../../common/event-bus/events.js";

export interface ProductPriceUpdatedIntegrationEvent extends IIntegrationEvent {
  readonly eventTypeName: "ProductPriceUpdatedIntegrationEvent";
  readonly productId: string;
  readonly sku: string;
  readonly previousUnitPrice: MoneyValue;
  readonly newUnitPrice: MoneyValue;
  readonly currency: string;
}

export function createProductPriceUpdatedIntegrationEvent(params: Omit<ProductPriceUpdatedIntegrationEvent, "eventTypeName">): ProductPriceUpdatedIntegrationEvent {
  return { ...params, eventTypeName: "ProductPriceUpdatedIntegrationEvent" };
}
