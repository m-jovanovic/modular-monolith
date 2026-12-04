import type { Clock, CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { InventoryUnitOfWork } from "../../../domain/index.js";
import type { ReleaseOrderStockCommand } from "./command.js";

export function createReleaseOrderStockCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<ReleaseOrderStockCommand, void> {
  return {
    async handle(command: ReleaseOrderStockCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        await repo.lockOrder(command.orderId);
        await repo.recordCancellation(command.orderId);
        const reservation = await repo.getReservationByOrderId(command.orderId);
        if (!reservation || reservation.status !== "Reserved") {
          return Result.ok();
        }

        const utcNow = deps.clock.utcNow();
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
    },
  };
}
