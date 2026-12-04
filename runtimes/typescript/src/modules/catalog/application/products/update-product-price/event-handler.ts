import type { DomainEventHandler, IEventBus } from "../../../../../common/application/index.js";
import type { ProductPriceUpdatedDomainEvent } from "../../../domain/index.js";
import { createProductPriceUpdatedIntegrationEvent } from "../../../integration-events/index.js";

export function createProductPriceUpdatedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ProductPriceUpdatedDomainEvent> {
  return {
    handlerName: "Catalog.ProductPriceUpdatedDomainEventHandler",
    eventType: "Catalog.ProductPriceUpdatedDomainEvent",
    async handle(domainEvent: ProductPriceUpdatedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createProductPriceUpdatedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          productId: domainEvent.productId,
          sku: domainEvent.sku,
          previousUnitPrice: domainEvent.previousUnitPrice,
          newUnitPrice: domainEvent.newUnitPrice,
          currency: domainEvent.currency,
        }),
      );
    },
  };
}
