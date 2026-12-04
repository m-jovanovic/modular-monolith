import type { Clock, CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { InventoryUnitOfWork } from "../../../domain/index.js";
import type { CommitDispatchedStockCommand } from "./command.js";

export function createCommitDispatchedStockCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<CommitDispatchedStockCommand, void> {
  return {
    async handle(command: CommitDispatchedStockCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const reservation = await repo.getReservationByOrderId(command.orderId);
        if (!reservation || reservation.status !== "Reserved") {
          return Result.ok();
        }

        const utcNow = deps.clock.utcNow();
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
    },
  };
}
