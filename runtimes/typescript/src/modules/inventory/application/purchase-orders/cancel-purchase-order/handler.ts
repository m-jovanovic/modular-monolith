import { type Clock, type CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { type InventoryUnitOfWork, PurchaseOrderErrors, cancelPurchaseOrder } from "../../../domain/index.js";
import type { CancelPurchaseOrderCommand } from "./command.js";

export function createCancelPurchaseOrderCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<CancelPurchaseOrderCommand, void> {
  return {
    async handle(command: CancelPurchaseOrderCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (_stock, orders) => {
        const order = await orders.getForUpdate(command.id);
        if (!order) return Result.fail(PurchaseOrderErrors.notFound);
        const updated = cancelPurchaseOrder(order, deps.clock.utcNow());
        if (updated.isFailure) return updated;
        if (order.status !== "Cancelled") await orders.update(updated.value);
        return Result.ok();
      });
    },
  };
}
