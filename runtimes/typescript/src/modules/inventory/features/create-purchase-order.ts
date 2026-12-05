import { InventoryDb } from "../database/inventory-db.js";
import { type Clock, isValidUuid } from "../../../common/application/index.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { InventoryErrors, openPurchaseOrder, PurchaseOrderErrors, validOrderQuantity, validSupplier } from "../domain/index.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../common/presentation/index.js";
import { INVENTORY_MODIFY_PERMISSION } from "./permissions.js";

export interface CreatePurchaseOrderCommand {
  readonly productId: string;
  readonly supplier: string;
  readonly quantity: number;
}

export function validateCreatePurchaseOrder(command: CreatePurchaseOrderCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidUuid(command.productId) || command.productId.trim() === "00000000-0000-0000-0000-000000000000") {
    errors.push(Errors.validationItem("ProductId.Invalid", "A valid productId is required."));
  }
  if (!validOrderQuantity(command.quantity)) {
    errors.push(Errors.validationItem("Quantity.Invalid", "Quantity must be between 1 and 1,000,000."));
  }
  if (!validSupplier(command.supplier)) {
    errors.push(Errors.validationItem("supplier.Invalid", "Supplier must be between 1 and 120 characters."));
  }
  return errors;
}

export class CreatePurchaseOrderCommandHandler {
  public constructor(
    private readonly deps: {
  db: InventoryDb;
  clock: Clock;
},
  ) {}

  public async handle(command: CreatePurchaseOrderCommand): Promise<Result<string>> {
    const failures = validateCreatePurchaseOrder(command);
    if (failures.length > 0) {
      return Result.fail<string>(Errors.validation(failures));
    }

    return this.deps.db.runInTransaction(async (repo, orders) => {
      const items = await repo.getByProductIdsForUpdate([command.productId]);
      const item = items.get(command.productId.toLowerCase());
      if (!item) return Result.fail(InventoryErrors.stockItemNotFound(command.productId));
      if (item.isDiscontinued) return Result.fail(PurchaseOrderErrors.discontinued);
      const order = openPurchaseOrder(item.productId, command.supplier, command.quantity, this.deps.clock.utcNow());
      if (order.isFailure) return order;
      await orders.insert(order.value);
      return Result.ok(order.value.id);
    });
  }
}

export function registerCreatePurchaseOrderEndpoint(
  router: Hono<OrbitHttpEnv>,
  handler: CreatePurchaseOrderCommandHandler,
): void {
  router.post("/api/inventory/purchase-orders", requirePermission(INVENTORY_MODIFY_PERMISSION), async (c) => {
    const body = await parseJsonBody<{ productId: string; supplier: string; quantity: number }>(c);
    if (body.isFailure) return resultProblemResponse(c, body);
    const result = await handler.handle(body.value);
    if (result.isFailure) return resultProblemResponse(c, result);
    return c.json({ purchaseOrderId: result.value }, 201);
  });
}
