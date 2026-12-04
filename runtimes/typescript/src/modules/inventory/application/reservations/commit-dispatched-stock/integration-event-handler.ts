import {
  type CommandHandler,
  type IIntegrationEventHandler,
  OrbitApplicationError,
} from "../../../../../common/application/index.js";
import type { ShipmentDispatchedIntegrationEvent } from "../../../../shipments/integration-events/index.js";
import type { CommitDispatchedStockCommand } from "./command.js";

export function createInventoryShipmentDispatchedIntegrationEventHandler(
  handler: CommandHandler<CommitDispatchedStockCommand, void>,
): IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
  return {
    handlerTypeName: "ShipmentDispatchedIntegrationEventHandler",
    async handle(integrationEvent: ShipmentDispatchedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        shipmentNumber: integrationEvent.shipmentNumber,
      });
      if (res.isFailure) {
        throw new OrbitApplicationError("CommitDispatchedStockCommand", res.error);
      }
    },
  };
}
