import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { OrderStockReservedIntegrationEvent } from "../../../../inventory/integration-events/index.js";
import type { ConfirmOrderStockCommand } from "./command.js";

export function createOrdersOrderStockReservedIntegrationEventHandler(
  handler: CommandHandler<ConfirmOrderStockCommand, void>,
): IIntegrationEventHandler<OrderStockReservedIntegrationEvent> {
  return {
    handlerTypeName: "OrderStockReservedIntegrationEventHandler",
    async handle(integrationEvent: OrderStockReservedIntegrationEvent): Promise<void> {
      const res = await handler.handle({ orderId: integrationEvent.orderId });
      if (res.isFailure) {
        throw new OrbitApplicationError("ConfirmOrderStockCommand", res.error);
      }
    },
  };
}
