import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { ShipmentDispatchedIntegrationEvent } from "../../../../shipments/integration-events/index.js";
import type { MarkOrderShippedCommand } from "./command.js";

export function createOrdersShipmentDispatchedIntegrationEventHandler(
  handler: CommandHandler<MarkOrderShippedCommand, void>,
): IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
  return {
    handlerTypeName: "ShipmentDispatchedIntegrationEventHandler",
    async handle(integrationEvent: ShipmentDispatchedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        carrier: integrationEvent.carrier,
        trackingCode: integrationEvent.trackingCode,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("MarkOrderShippedCommand", res.error);
      }
    },
  };
}
