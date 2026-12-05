import { InventoryDb } from "../database/inventory-db.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { InventoryErrors, PurchaseOrderErrors, receivePurchaseOrder, validOrderQuantity } from "../domain/index.js";
import { type Clock, isValidUuid } from "../../../common/application/index.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../common/presentation/index.js";
import { INVENTORY_MODIFY_PERMISSION } from "./permissions.js";

export interface ReceivePurchaseOrderCommand {
  readonly id: string;
  readonly receiptReference: string;
  readonly quantity: number;
}

export function validateReceivePurchaseOrder(command: ReceivePurchaseOrderCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!validOrderQuantity(command.quantity)) {
    errors.push(Errors.validationItem("Quantity.Invalid", "Quantity must be between 1 and 1,000,000."));
  }
  const length = typeof command.receiptReference === "string" ? [...command.receiptReference.trim()].length : 0;
  if (length < 1 || length > 100) {
    errors.push(Errors.validationItem("receiptReference.Invalid", "Receipt reference must be between 1 and 100 characters."));
  }
  return errors;
}

export class ReceivePurchaseOrderCommandHandler {
  public constructor(
    private readonly deps: {
  db: InventoryDb;
  clock: Clock;
},
  ) {}

  public async handle(command: ReceivePurchaseOrderCommand): Promise<Result<void>> {
    const failures = validateReceivePurchaseOrder(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    return this.deps.db.runInTransaction(async (repo, orders) => {
      const order = await orders.getForUpdate(command.id);
      if (!order) return Result.fail(PurchaseOrderErrors.notFound);
      const reference = command.receiptReference.trim();
      const previous = await orders.getReceiptQuantity(order.id, reference);
      if (previous !== null) {
        return previous === command.quantity ? Result.ok() : Result.fail(PurchaseOrderErrors.duplicateReference);
      }

      const now = this.deps.clock.utcNow();
      const updated = receivePurchaseOrder(order, command.quantity, now);
      if (updated.isFailure) return updated;
      const items = await repo.getByProductIdsForUpdate([order.productId]);
      const item = items.get(order.productId);
      if (!item) return Result.fail(InventoryErrors.stockItemNotFound(order.productId));
      if (item.isDiscontinued) return Result.fail(PurchaseOrderErrors.discontinued);
      if (item.quantityOnHand > 2_147_483_647 - command.quantity) {
        return Result.fail(PurchaseOrderErrors.stockCapacityExceeded);
      }
      const movement = item.restock(command.quantity, reference, now);
      if (movement.isFailure) return movement;

      await orders.insertReceipt(order.id, reference, command.quantity);
      await orders.update(updated.value);
      await repo.updateStockItem(item);
      await repo.insertMovement(movement.value);
      return Result.ok();
    });
  }
}

export function registerReceivePurchaseOrderEndpoint(
  router: Hono<OrbitHttpEnv>,
  handler: ReceivePurchaseOrderCommandHandler,
): void {
  router.post("/api/inventory/purchase-orders/:id/receive", requirePermission(INVENTORY_MODIFY_PERMISSION), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) return c.body(null, 404);
    const body = await parseJsonBody<{ receiptReference: string; quantity: number }>(c);
    if (body.isFailure) return resultProblemResponse(c, body);
    const result = await handler.handle({ ...body.value, id });
    if (result.isFailure) return resultProblemResponse(c, result);
    return c.body(null, 204);
  });
}
