import { InventoryDb } from "../database/inventory-db.js";
import { type Clock, AppError } from "../../../common/kernel.js";
import { type IIntegrationEventHandler } from "../../../common/event-bus/events.js";
import { Result } from "../../../common/domain/index.js";
import type { ShipmentDispatchedIntegrationEvent } from "../../shipments/contracts/index.js";

export interface CommitDispatchedStockCommand {
  readonly orderId: string;
  readonly shipmentNumber: string;
}

export class CommitDispatchedStockCommandHandler {
  public constructor(
    private readonly deps: {
  db: InventoryDb;
  clock: Clock;
},
  ) {}

  public async handle(command: CommitDispatchedStockCommand): Promise<Result<void>> {
    return this.deps.db.runInTransaction(async (tx) => {
      const reservation = await tx.getReservationByOrderId(command.orderId);
      if (!reservation || reservation.status !== "Reserved") {
        return Result.ok();
      }

      const utcNow = this.deps.clock();
      const productIds = Array.from(
        new Set(reservation.lines.map((l) => l.productId.toLowerCase())),
      ).sort();
      const lockedItems = await tx.getByProductIdsForUpdate(productIds);

      if (!reservation.markCommitted(utcNow)) {
        return Result.ok();
      }

      for (const line of reservation.lines) {
        const stockItem = lockedItems.get(line.productId.toLowerCase());
        if (stockItem) {
          const movement = stockItem.commitDispatch(
            line.quantity,
            command.shipmentNumber,
            utcNow,
          );
          await tx.updateStockItem(stockItem);
          await tx.insertMovement(movement);
        }
      }

      await tx.updateReservation(reservation);
      return Result.ok();
    });
  }
}

export function createInventoryShipmentDispatchedIntegrationEventHandler(
  handler: CommitDispatchedStockCommandHandler,
): IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
  return {
    handlerTypeName: "ShipmentDispatchedIntegrationEventHandler",
    async handle(integrationEvent: ShipmentDispatchedIntegrationEvent): Promise<void> {
      const res = await handler.handle({
        orderId: integrationEvent.orderId,
        shipmentNumber: integrationEvent.shipmentNumber,
      });
      if (res.isFailure) {
        throw new AppError("CommitDispatchedStockCommand", res.error);
      }
    },
  };
}
