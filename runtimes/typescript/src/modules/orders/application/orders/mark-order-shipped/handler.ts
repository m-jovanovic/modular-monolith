import type { Clock, CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { OrdersUnitOfWork } from "../../../domain/index.js";
import type { MarkOrderShippedCommand } from "./command.js";

export function createMarkOrderShippedCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<MarkOrderShippedCommand, void> {
  return {
    async handle(command: MarkOrderShippedCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ orders }) => {
        const order = await orders.getById(command.orderId);
        if (!order) {
          return Result.ok();
        }
        order.markShipped(command.carrier, command.trackingCode, deps.clock.utcNow());
        await orders.update(order);
        return Result.ok();
      });
    },
  };
}
