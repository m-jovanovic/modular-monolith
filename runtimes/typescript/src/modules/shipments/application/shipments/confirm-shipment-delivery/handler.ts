import {
  type Clock,
  type CommandHandler,
  withValidation,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { ShipmentErrors, type ShipmentsUnitOfWork } from "../../../domain/index.js";
import type { ConfirmShipmentDeliveryCommand } from "./command.js";
import { validateConfirmShipmentDelivery } from "./validator.js";

export function createConfirmShipmentDeliveryCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<ConfirmShipmentDeliveryCommand, void> {
  return withValidation(validateConfirmShipmentDelivery, {
    async handle(command: ConfirmShipmentDeliveryCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        const shipment = await repo.getById(command.shipmentId);
        if (!shipment) {
          return Result.fail(ShipmentErrors.notFound(command.shipmentId));
        }
        const res = shipment.confirmDelivery(deps.clock.utcNow());
        if (res.isFailure) {
          return res;
        }
        await repo.update(shipment);
        return Result.ok();
      });
    },
  });
}
