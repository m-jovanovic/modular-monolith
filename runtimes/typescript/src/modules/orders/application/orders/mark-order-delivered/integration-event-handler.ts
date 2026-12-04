import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { ShipmentDeliveredIntegrationEvent } from "../../../../shipments/integration-events/index.js";
import type { MarkOrderDeliveredCommand } from "./command.js";

export function createOrdersShipmentDeliveredIntegrationEventHandler(
  handler: CommandHandler<MarkOrderDeliveredCommand, void>,
): IIntegrationEventHandler<ShipmentDeliveredIntegrationEvent> {
  return {
    handlerTypeName: "ShipmentDeliveredIntegrationEventHandler",
    async handle(integrationEvent: ShipmentDeliveredIntegrationEvent): Promise<void> {
      const res = await handler.handle({ orderId: integrationEvent.orderId });
      if (res.isFailure) {
        throw new OrbitApplicationError("MarkOrderDeliveredCommand", res.error);
      }
    },
  };
}
