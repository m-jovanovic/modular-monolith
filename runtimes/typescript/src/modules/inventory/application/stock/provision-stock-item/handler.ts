import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { type InventoryUnitOfWork, StockItem } from "../../../domain/index.js";
import type { ProvisionStockItemCommand } from "./command.js";
import { validateProvisionStockItem } from "./validator.js";

export function createProvisionStockItemCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<ProvisionStockItemCommand, void> {
  return withValidation(validateProvisionStockItem, {
    async handle(command: ProvisionStockItemCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const existing = await repo.getByProductId(command.productId);
        if (existing) {
          return Result.ok();
        }

        const { item, initialMovement } = StockItem.provision({
          productId: command.productId,
          sku: command.sku,
          productName: command.productName,
          initialQuantity: command.initialQuantity,
          reorderThreshold: command.reorderThreshold,
          utcNow: deps.clock.utcNow(),
        });

        await repo.insertStockItem(item);
        if (initialMovement) {
          await repo.insertMovement(initialMovement);
        }
        return Result.ok();
      });
    },
  });
}
