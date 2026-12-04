import { type Clock, type CommandHandler, withValidation } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { InventoryErrors, type InventoryUnitOfWork, PurchaseOrderErrors, openPurchaseOrder } from "../../../domain/index.js";
import type { CreatePurchaseOrderCommand } from "./command.js";
import { validateCreatePurchaseOrder } from "./validator.js";

export function createCreatePurchaseOrderCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<CreatePurchaseOrderCommand, string> {
  return withValidation(validateCreatePurchaseOrder, {
    async handle(command: CreatePurchaseOrderCommand): Promise<Result<string>> {
      return deps.unitOfWork.runInTransaction(async (repo, orders) => {
        const items = await repo.getByProductIdsForUpdate([command.productId]);
        const item = items.get(command.productId.toLowerCase());
        if (!item) return Result.fail(InventoryErrors.stockItemNotFound(command.productId));
        if (item.isDiscontinued) return Result.fail(PurchaseOrderErrors.discontinued);
        const order = openPurchaseOrder(item.productId, command.supplier, command.quantity, deps.clock.utcNow());
        if (order.isFailure) return order;
        await orders.insert(order.value);
        return Result.ok(order.value.id);
      });
    },
  });
}
