import { type Clock, type CommandHandler, withValidation } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { InventoryErrors, type InventoryUnitOfWork, PurchaseOrderErrors, receivePurchaseOrder } from "../../../domain/index.js";
import type { ReceivePurchaseOrderCommand } from "./command.js";
import { validateReceivePurchaseOrder } from "./validator.js";

export function createReceivePurchaseOrderCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<ReceivePurchaseOrderCommand, void> {
  return withValidation(validateReceivePurchaseOrder, {
    async handle(command: ReceivePurchaseOrderCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo, orders) => {
        const order = await orders.getForUpdate(command.id);
        if (!order) return Result.fail(PurchaseOrderErrors.notFound);
        const reference = command.receiptReference.trim();
        const previous = await orders.getReceiptQuantity(order.id, reference);
        if (previous !== null) {
          return previous === command.quantity ? Result.ok() : Result.fail(PurchaseOrderErrors.duplicateReference);
        }

        const now = deps.clock.utcNow();
        const updated = receivePurchaseOrder(order, command.quantity, now);
        if (updated.isFailure) return updated;
        const items = await repo.getByProductIdsForUpdate([order.productId]);
        const item = items.get(order.productId);
        if (!item) return Result.fail(InventoryErrors.stockItemNotFound(order.productId));
        if (item.isDiscontinued) return Result.fail(PurchaseOrderErrors.discontinued);
        if (item.quantityOnHand > 2_147_483_647 - command.quantity) {
          return Result.fail(PurchaseOrderErrors.stockCapacityExceeded);
        }
        const movement = item.restock(command.quantity, reference, now);
        if (movement.isFailure) return movement;

        await orders.insertReceipt(order.id, reference, command.quantity);
        await orders.update(updated.value);
        await repo.updateStockItem(item);
        await repo.insertMovement(movement.value);
        return Result.ok();
      });
    },
  });
}
