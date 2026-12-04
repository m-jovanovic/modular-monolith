import type { DomainEventHandler, IEventBus } from "../../../../../common/application/index.js";
import type { ProductPublishedDomainEvent } from "../../../domain/index.js";
import { createProductPublishedIntegrationEvent } from "../../../integration-events/index.js";

export function createProductPublishedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ProductPublishedDomainEvent> {
  return {
    handlerName: "Catalog.ProductPublishedDomainEventHandler",
    eventType: "Catalog.ProductPublishedDomainEvent",
    async handle(domainEvent: ProductPublishedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createProductPublishedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          productId: domainEvent.productId,
          sku: domainEvent.sku,
          name: domainEvent.name,
          unitPrice: domainEvent.unitPrice,
          currency: domainEvent.currency,
          initialStockQuantity: domainEvent.initialStockQuantity,
          reorderThreshold: domainEvent.reorderThreshold,
        }),
      );
    },
  };
}
