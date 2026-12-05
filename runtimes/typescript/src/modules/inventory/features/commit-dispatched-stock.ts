import { InventoryDb } from "../database/inventory-db.js";
import { type Clock, type IIntegrationEventHandler, OrbitApplicationError } from "../../../common/application/index.js";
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
    return this.deps.db.runInTransaction(async (repo) => {
      const reservation = await repo.getReservationByOrderId(command.orderId);
      if (!reservation || reservation.status !== "Reserved") {
        return Result.ok();
      }

      const utcNow = this.deps.clock.utcNow();
      const productIds = Array.from(
        new Set(reservation.lines.map((l) => l.productId.toLowerCase())),
      ).sort();
      const lockedItems = await repo.getByProductIdsForUpdate(productIds);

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
          await repo.updateStockItem(stockItem);
          await repo.insertMovement(movement);
        }
      }

      await repo.updateReservation(reservation);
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
        throw new OrbitApplicationError("CommitDispatchedStockCommand", res.error);
      }
    },
  };
}
