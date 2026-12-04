import type { Clock, CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { InventoryUnitOfWork } from "../../../domain/index.js";
import type { MarkStockDiscontinuedCommand } from "./command.js";

export function createMarkStockDiscontinuedCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<MarkStockDiscontinuedCommand, void> {
  return {
    async handle(command: MarkStockDiscontinuedCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const locked = await repo.getByProductIdsForUpdate([command.productId]);
        const item = locked.get(command.productId.toLowerCase());
        if (!item) {
          return Result.ok();
        }
        item.markDiscontinued(deps.clock.utcNow());
        await repo.updateStockItem(item);
        return Result.ok();
      });
    },
  };
}
