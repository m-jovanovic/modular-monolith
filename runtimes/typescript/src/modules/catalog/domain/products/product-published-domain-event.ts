import type { IDomainEvent, Money } from "../../../../common/domain/index.js";

export interface ProductPublishedDomainEvent extends IDomainEvent {
  readonly eventType: "Catalog.ProductPublishedDomainEvent";
  readonly productId: string;
  readonly sku: string;
  readonly name: string;
  readonly unitPrice: Money;
  readonly currency: string;
}
