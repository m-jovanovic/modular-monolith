import type { Clock, CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { OrdersUnitOfWork } from "../../../domain/index.js";
import type { MarkOrderDeliveredCommand } from "./command.js";

export function createMarkOrderDeliveredCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<MarkOrderDeliveredCommand, void> {
  return {
    async handle(command: MarkOrderDeliveredCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ orders }) => {
        const order = await orders.getById(command.orderId);
        if (!order) {
          return Result.ok();
        }
        order.markDelivered(deps.clock.utcNow());
        await orders.update(order);
        return Result.ok();
      });
    },
  };
}
