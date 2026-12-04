import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { OrderErrors, type OrdersUnitOfWork } from "../../../domain/index.js";
import type { CancelOrderCommand } from "./command.js";
import { validateCancelOrder } from "./validator.js";

export function createCancelOrderCommandHandler(deps: {
  unitOfWork: OrdersUnitOfWork;
  clock: Clock;
}): CommandHandler<CancelOrderCommand, void> {
  return withValidation(validateCancelOrder, {
    async handle(command: CancelOrderCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async ({ orders }) => {
        const order = await orders.getById(command.orderId);
        if (!order || (command.customerId && order.customerId !== command.customerId)) {
          return Result.fail(OrderErrors.notFound(command.orderId));
        }

        const res = order.cancel(command.reason, deps.clock.utcNow());
        if (res.isFailure) {
          return res;
        }

        await orders.update(order);
        return Result.ok();
      });
    },
  });
}
