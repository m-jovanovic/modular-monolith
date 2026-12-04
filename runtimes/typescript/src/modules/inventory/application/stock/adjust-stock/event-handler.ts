import type { DomainEventHandler, IEventBus } from "../../../../../common/application/index.js";
import type { LowStockDetectedDomainEvent } from "../../../domain/index.js";
import { createLowStockDetectedIntegrationEvent } from "../../../integration-events/index.js";

export function createLowStockDetectedDomainEventHandler(deps: {
  eventBus: IEventBus;
}): DomainEventHandler<LowStockDetectedDomainEvent> {
  return {
    handlerName: "Inventory.LowStockDetectedDomainEventHandler",
    eventType: "Inventory.LowStockDetectedDomainEvent",
    async handle(domainEvent: LowStockDetectedDomainEvent): Promise<void> {
      await deps.eventBus.publish(
        createLowStockDetectedIntegrationEvent({
          id: domainEvent.id,
          occurredOnUtc: domainEvent.occurredOnUtc,
          productId: domainEvent.productId,
          sku: domainEvent.sku,
          productName: domainEvent.productName,
          availableQuantity: domainEvent.availableQuantity,
          reorderThreshold: domainEvent.reorderThreshold,
        }),
      );
    },
  };
}
