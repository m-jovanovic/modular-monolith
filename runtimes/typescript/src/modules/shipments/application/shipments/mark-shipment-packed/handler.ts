import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { ShipmentErrors, type ShipmentsUnitOfWork } from "../../../domain/index.js";
import type { MarkShipmentPackedCommand } from "./command.js";
import { validateMarkShipmentPacked } from "./validator.js";

export function createMarkShipmentPackedCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<MarkShipmentPackedCommand, void> {
  return withValidation(validateMarkShipmentPacked, {
    async handle(command: MarkShipmentPackedCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const shipment = await repo.getById(command.shipmentId);
        if (!shipment) {
          return Result.fail(ShipmentErrors.notFound(command.shipmentId));
        }
        const res = shipment.markPacked(deps.clock.utcNow());
        if (res.isFailure) {
          return res;
        }
        await repo.update(shipment);
        return Result.ok();
      });
    },
  });
}
