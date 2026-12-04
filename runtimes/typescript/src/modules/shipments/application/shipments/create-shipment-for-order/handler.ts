import type { Clock, CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { Shipment, type ShipmentsUnitOfWork } from "../../../domain/index.js";
import type { CreateShipmentForOrderCommand } from "./command.js";

export function createCreateShipmentForOrderCommandHandler(deps: {
  unitOfWork: ShipmentsUnitOfWork;
  clock: Clock;
}): CommandHandler<CreateShipmentForOrderCommand, string> {
  return {
    async handle(command: CreateShipmentForOrderCommand): Promise<Result<string>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        await repo.lockOrder(command.orderId);
        const existing = await repo.getByOrderId(command.orderId);
        if (existing) {
          return Result.ok(existing.id);
        }

        const shipment = Shipment.create({
          orderId: command.orderId,
          orderNumber: command.orderNumber,
          recipientName: command.recipientName,
          shippingStreet: command.shippingStreet,
          shippingCity: command.shippingCity,
          shippingCountry: command.shippingCountry,
          shippingPostalCode: command.shippingPostalCode,
          items: command.items,
          utcNow: deps.clock.utcNow(),
        });

        if (await repo.isOrderCancelled(command.orderId)) shipment.cancelBeforeDispatch(deps.clock.utcNow());
        await repo.insert(shipment, command.customerId ?? null);
        return Result.ok(shipment.id);
      });
    },
  };
}
