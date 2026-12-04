import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { ShipmentErrors, type ShipmentsUnitOfWork } from "../../../domain/index.js";
import type { StartShipmentPickingCommand } from "./command.js";
import { validateStartShipmentPicking } from "./validator.js";

export function createStartShipmentPickingCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<StartShipmentPickingCommand, void> {
  return withValidation(validateStartShipmentPicking, {
    async handle(command: StartShipmentPickingCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const shipment = await repo.getById(command.shipmentId);
        if (!shipment) {
          return Result.fail(ShipmentErrors.notFound(command.shipmentId));
        }
        const res = shipment.startPicking(deps.clock.utcNow());
        if (res.isFailure) {
          return res;
        }
        await repo.update(shipment);
        return Result.ok();
      });
    },
  });
}
