import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { ProductDiscontinuedIntegrationEvent } from "../../../../catalog/integration-events/index.js";
import type { MarkStockDiscontinuedCommand } from "./command.js";

export function createProductDiscontinuedIntegrationEventHandler(
  handler: CommandHandler<MarkStockDiscontinuedCommand, void>,
): IIntegrationEventHandler<ProductDiscontinuedIntegrationEvent> {
  return {
    handlerTypeName: "ProductDiscontinuedIntegrationEventHandler",
    async handle(integrationEvent: ProductDiscontinuedIntegrationEvent): Promise<void> {
      const res = await handler.handle({ productId: integrationEvent.productId });
      if (res.isFailure) {
        throw new OrbitApplicationError("MarkStockDiscontinuedCommand", res.error);
      }
    },
  };
}
