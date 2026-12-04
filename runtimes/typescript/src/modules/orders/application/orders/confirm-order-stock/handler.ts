import type { Clock, CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { OrdersUnitOfWork } from "../../../domain/index.js";
import type { ConfirmOrderStockCommand } from "./command.js";

export function createConfirmOrderStockCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<ConfirmOrderStockCommand, void> {
  return {
    async handle(command: ConfirmOrderStockCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ orders }) => {
        const order = await orders.getById(command.orderId);
        if (!order) {
          return Result.ok();
        }
        order.confirmStock(deps.clock.utcNow());
        await orders.update(order);
        return Result.ok();
      });
    },
  };
}
