import type { Clock, CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { OrdersUnitOfWork } from "../../../domain/index.js";
import type { RejectOrderStockCommand } from "./command.js";

export function createRejectOrderStockCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<RejectOrderStockCommand, void> {
  return {
    async handle(command: RejectOrderStockCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ orders }) => {
        const order = await orders.getById(command.orderId);
        if (!order) {
          return Result.ok();
        }
        order.rejectNoStock(command.reason, deps.clock.utcNow());
        await orders.update(order);
        return Result.ok();
      });
    },
  };
}
