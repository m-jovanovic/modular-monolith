import { ShipmentsDb } from "../database/shipments-db.js";
import { type Clock, type IIntegrationEventHandler, OrbitApplicationError } from "../../../common/application/index.js";
import { Result } from "../../../common/domain/index.js";
import type { OrderCancelledIntegrationEvent } from "../../orders/contracts/index.js";

export interface CancelShipmentByOrderCommand {
  readonly orderId: string;
}

export class CancelShipmentByOrderCommandHandler {
  public constructor(
    private readonly deps: {
  db: ShipmentsDb;
  clock: Clock;
},
  ) {}

  public async handle(command: CancelShipmentByOrderCommand): Promise<Result<void>> {
    return this.deps.db.runInTransaction(async (repo) => {
      await repo.lockOrder(command.orderId);
      await repo.recordCancellation(command.orderId);
      const shipment = await repo.getByOrderId(command.orderId);
      if (!shipment) {
        return Result.ok();
      }
      const res = shipment.cancelBeforeDispatch(this.deps.clock.utcNow());
      if (res.isFailure) {
        // Preserve warehouse integrity if already dispatched/delivered
        return Result.ok();
      }
      await repo.update(shipment);
      return Result.ok();
    });
  }
}

export function createShipmentsOrderCancelledIntegrationEventHandler(
  handler: CancelShipmentByOrderCommandHandler,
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
