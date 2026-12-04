import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { InventoryErrors, type InventoryUnitOfWork } from "../../../domain/index.js";
import type { RestockItemCommand } from "./command.js";
import { validateRestockItem } from "./validator.js";

export function createRestockItemCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<RestockItemCommand, void> {
  return withValidation(validateRestockItem, {
    async handle(command: RestockItemCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const locked = await repo.getByProductIdsForUpdate([command.productId]);
        const item = locked.get(command.productId.toLowerCase());
        if (!item) {
          return Result.fail(InventoryErrors.stockItemNotFound(command.productId));
        }

        const res = item.restock(command.quantity, command.reference, deps.clock.utcNow());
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
