import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { OrderCancelledIntegrationEvent } from "../../../../orders/integration-events/index.js";
import type { CancelShipmentByOrderCommand } from "./command.js";

export function createShipmentsOrderCancelledIntegrationEventHandler(
  handler: CommandHandler<CancelShipmentByOrderCommand, void>,
): IIntegrationEventHandler<OrderCancelledIntegrationEvent> {
  return {
    handlerTypeName: "OrderCancelledIntegrationEventHandler",
    async handle(integrationEvent: OrderCancelledIntegrationEvent): Promise<void> {
      const res = await handler.handle({ orderId: integrationEvent.orderId });
      if (res.isFailure) {
        throw new OrbitApplicationError("CancelShipmentByOrderCommand", res.error);
      }
    },
  };
}
