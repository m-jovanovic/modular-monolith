import type { Clock, CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { ShipmentsUnitOfWork } from "../../../domain/index.js";
import type { CancelShipmentByOrderCommand } from "./command.js";

export function createCancelShipmentByOrderCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<CancelShipmentByOrderCommand, void> {
  return {
    async handle(command: CancelShipmentByOrderCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        await repo.lockOrder(command.orderId);
        await repo.recordCancellation(command.orderId);
        const shipment = await repo.getByOrderId(command.orderId);
        if (!shipment) {
          return Result.ok();
        }
        const res = shipment.cancelBeforeDispatch(deps.clock.utcNow());
        if (res.isFailure) {
          // Preserve warehouse integrity if already dispatched/delivered
          return Result.ok();
        }
        await repo.update(shipment);
        return Result.ok();
      });
    },
  };
}
