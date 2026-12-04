import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { ProductPublishedIntegrationEvent } from "../../../../catalog/integration-events/index.js";
import type { ProvisionStockItemCommand } from "./command.js";

export function createProductPublishedIntegrationEventHandler(
  handler: CommandHandler<ProvisionStockItemCommand, void>,
): IIntegrationEventHandler<ProductPublishedIntegrationEvent> {
  return {
    handlerTypeName: "ProductPublishedIntegrationEventHandler",
    async handle(integrationEvent: ProductPublishedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        productId: integrationEvent.productId,
        sku: integrationEvent.sku,
        productName: integrationEvent.name,
        initialQuantity: integrationEvent.initialStockQuantity,
        reorderThreshold: integrationEvent.reorderThreshold,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("ProvisionStockItemCommand", res.error);
      }
    },
  };
}
