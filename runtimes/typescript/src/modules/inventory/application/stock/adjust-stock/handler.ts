import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { InventoryErrors, type InventoryUnitOfWork } from "../../../domain/index.js";
import type { AdjustStockCommand } from "./command.js";
import { validateAdjustStock } from "./validator.js";

export function createAdjustStockCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<AdjustStockCommand, void> {
  return withValidation(validateAdjustStock, {
    async handle(command: AdjustStockCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const locked = await repo.getByProductIdsForUpdate([command.productId]);
        const item = locked.get(command.productId.toLowerCase());
        if (!item) {
          return Result.fail(InventoryErrors.stockItemNotFound(command.productId));
        }

        const res = item.adjust(
          command.quantityDelta,
          command.reorderThreshold,
          command.reason,
          deps.clock.utcNow(),
        );
        if (res.isFailure) {
          return Result.fail(res.error);
        }

        await repo.updateStockItem(item);
        await repo.insertMovement(res.value);
        return Result.ok();
      });
    },
  });
}
