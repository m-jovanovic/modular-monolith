import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { ShipmentErrors, type ShipmentsUnitOfWork } from "../../../domain/index.js";
import type { DispatchShipmentCommand } from "./command.js";
import { validateDispatchShipment } from "./validator.js";

export function createDispatchShipmentCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<DispatchShipmentCommand, void> {
  return withValidation(validateDispatchShipment, {
    async handle(command: DispatchShipmentCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const shipment = await repo.getById(command.shipmentId);
        if (!shipment) {
          return Result.fail(ShipmentErrors.notFound(command.shipmentId));
        }
        const res = shipment.dispatch(command.carrier, command.trackingCode, deps.clock.utcNow());
        if (res.isFailure) {
          return res;
        }
        await repo.update(shipment);
        return Result.ok();
      });
    },
  });
}
