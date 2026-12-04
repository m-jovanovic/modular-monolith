import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { OrderStockRejectedIntegrationEvent } from "../../../../inventory/integration-events/index.js";
import type { RejectOrderStockCommand } from "./command.js";

export function createOrdersOrderStockRejectedIntegrationEventHandler(
  handler: CommandHandler<RejectOrderStockCommand, void>,
): IIntegrationEventHandler<OrderStockRejectedIntegrationEvent> {
  return {
    handlerTypeName: "OrderStockRejectedIntegrationEventHandler",
    async handle(integrationEvent: OrderStockRejectedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        reason: integrationEvent.reason,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("RejectOrderStockCommand", res.error);
      }
    },
  };
}
