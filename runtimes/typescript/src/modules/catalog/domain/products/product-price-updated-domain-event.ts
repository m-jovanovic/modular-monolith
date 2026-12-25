import type { IDomainEvent, Money } from "../../../../common/domain/index.js";

export interface ProductPriceUpdatedDomainEvent extends IDomainEvent {
  readonly eventType: "Catalog.ProductPriceUpdatedDomainEvent";
  readonly productId: string;
  readonly sku: string;
  readonly previousUnitPrice: Money;
  readonly newUnitPrice: Money;
  readonly currency: string;
}
