import { InventoryDb } from "../database/inventory-db.js";
import { type Clock, type IIntegrationEventHandler, OrbitApplicationError } from "../../../common/application/index.js";
import { Result } from "../../../common/domain/index.js";
import type { OrderCancelledIntegrationEvent } from "../../orders/contracts/index.js";

export interface ReleaseOrderStockCommand {
  readonly orderId: string;
  readonly orderNumber: string;
}

export class ReleaseOrderStockCommandHandler {
  public constructor(
    private readonly deps: {
  db: InventoryDb;
  clock: Clock;
},
  ) {}

  public async handle(command: ReleaseOrderStockCommand): Promise<Result<void>> {
    return this.deps.db.runInTransaction(async (repo) => {
      await repo.lockOrder(command.orderId);
      await repo.recordCancellation(command.orderId);
      const reservation = await repo.getReservationByOrderId(command.orderId);
      if (!reservation || reservation.status !== "Reserved") {
        return Result.ok();
      }

      const utcNow = this.deps.clock.utcNow();
      const productIds = Array.from(
        new Set(reservation.lines.map((l) => l.productId.toLowerCase())),
      ).sort();
      const lockedItems = await repo.getByProductIdsForUpdate(productIds);

      if (!reservation.markReleased(utcNow)) {
        return Result.ok();
      }

      for (const line of reservation.lines) {
        const stockItem = lockedItems.get(line.productId.toLowerCase());
        if (stockItem) {
          const movement = stockItem.releaseReservation(
            line.quantity,
            command.orderNumber,
            utcNow,
          );
          await repo.updateStockItem(stockItem);
          await repo.insertMovement(movement);
        }
      }

      await repo.updateReservation(reservation);
      return Result.ok();
    });
  }
}

export function createInventoryOrderCancelledIntegrationEventHandler(
  handler: ReleaseOrderStockCommandHandler,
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
