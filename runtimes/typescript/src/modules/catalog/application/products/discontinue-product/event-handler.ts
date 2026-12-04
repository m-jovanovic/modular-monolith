import type { DomainEventHandler, IEventBus } from "../../../../../common/application/index.js";
import type { ProductDiscontinuedDomainEvent } from "../../../domain/index.js";
import { createProductDiscontinuedIntegrationEvent } from "../../../integration-events/index.js";

export function createProductDiscontinuedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<ProductDiscontinuedDomainEvent> {
  return {
    handlerName: "Catalog.ProductDiscontinuedDomainEventHandler",
    eventType: "Catalog.ProductDiscontinuedDomainEvent",
    async handle(domainEvent: ProductDiscontinuedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createProductDiscontinuedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          productId: domainEvent.productId,
          sku: domainEvent.sku,
        }),
      );
    },
  };
}
