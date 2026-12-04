import type { Clock, CommandHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import {
  type InventoryUnitOfWork,
  type ReservedLineSnapshot,
  StockReservation,
} from "../../../domain/index.js";
import type { ReserveOrderStockCommand } from "./command.js";

export function createReserveOrderStockCommandHandler(deps: {
  unitOfWork: InventoryUnitOfWork;
  clock: Clock;
}): CommandHandler<ReserveOrderStockCommand, void> {
  return {
    async handle(command: ReserveOrderStockCommand): Promise<Result<void>> {
      return deps.unitOfWork.runInTransaction(async (repo) => {
        await repo.lockOrder(command.orderId);
        if (await repo.isOrderCancelled(command.orderId)) return Result.ok();
        const existing = await repo.getReservationByOrderId(command.orderId);
        if (existing) {
          return Result.ok();
        }

        const utcNow = deps.clock.utcNow();
        const distinctProductIds = Array.from(
          new Set(command.lines.map((l) => l.productId.toLowerCase())),
        ).sort();

        const lockedItems = await repo.getByProductIdsForUpdate(distinctProductIds);

        const shortages: string[] = [];
        for (const line of command.lines) {
          const stockItem = lockedItems.get(line.productId.toLowerCase());
          if (!stockItem) {
            shortages.push(`SKU '${line.sku}' has not been provisioned in warehouse inventory.`);
            continue;
          }
          if (stockItem.availableQuantity < line.quantity) {
            shortages.push(
              `SKU '${line.sku}' requested ${line.quantity} but only ${stockItem.availableQuantity} available.`,
            );
          }
        }

        if (shortages.length > 0) {
          const rejected = StockReservation.createRejected({
            orderId: command.orderId,
            orderNumber: command.orderNumber,
            recipientName: command.recipientName,
            shippingStreet: command.shippingStreet,
            shippingCity: command.shippingCity,
            shippingCountry: command.shippingCountry,
            shippingPostalCode: command.shippingPostalCode,
            reason: shortages.join(" "),
            utcNow,
          });
          await repo.insertReservation(rejected);
          return Result.ok();
        }

        const reservedSnapshots: ReservedLineSnapshot[] = [];
        for (const line of command.lines) {
          const stockItem = lockedItems.get(line.productId.toLowerCase())!;
          const reserveResult = stockItem.reserve(line.quantity, command.orderNumber, utcNow);
          if (reserveResult.isFailure) {
            return Result.fail(reserveResult.error);
          }
          await repo.updateStockItem(stockItem);
          await repo.insertMovement(reserveResult.value);
          reservedSnapshots.push({
            productId: line.productId,
            sku: stockItem.sku,
            productName: stockItem.productName,
            quantity: line.quantity,
          });
        }

        const reservation = StockReservation.createReserved({
          customerId: command.customerId ?? null,
          orderId: command.orderId,
          orderNumber: command.orderNumber,
          recipientName: command.recipientName,
          shippingStreet: command.shippingStreet,
          shippingCity: command.shippingCity,
          shippingCountry: command.shippingCountry,
          shippingPostalCode: command.shippingPostalCode,
          items: reservedSnapshots,
          utcNow,
        });

        await repo.insertReservation(reservation);
        return Result.ok();
      });
    },
  };
}
