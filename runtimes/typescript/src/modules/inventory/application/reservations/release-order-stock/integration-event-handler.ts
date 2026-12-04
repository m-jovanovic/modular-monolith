import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { OrderCancelledIntegrationEvent } from "../../../../orders/integration-events/index.js";
import type { ReleaseOrderStockCommand } from "./command.js";

export function createInventoryOrderCancelledIntegrationEventHandler(
  handler: CommandHandler<ReleaseOrderStockCommand, void>,
): IIntegrationEventHandler<OrderCancelledIntegrationEvent> {
  return {
    handlerTypeName: "OrderCancelledIntegrationEventHandler",
    async handle(integrationEvent: OrderCancelledIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        orderNumber: integrationEvent.orderNumber,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("ReleaseOrderStockCommand", res.error);
      }
    },
  };
}
