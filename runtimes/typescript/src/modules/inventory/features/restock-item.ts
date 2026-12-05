import { InventoryDb } from "../database/inventory-db.js";
import { type Clock, isValidUuid } from "../../../common/application/index.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { InventoryErrors } from "../domain/index.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../common/presentation/index.js";
import { INVENTORY_MODIFY_PERMISSION } from "./permissions.js";

export interface RestockItemCommand {
  readonly productId: string;
  readonly quantity: number;
  readonly reference: string;
}

export function validateRestockItem(cmd: RestockItemCommand): readonly DomainError[] {
  const errs: DomainError[] = [];
  if (!isValidUuid(cmd.productId)) {
    errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
  }
  if (typeof cmd.quantity !== "number" || !Number.isInteger(cmd.quantity) || cmd.quantity <= 0) {
    errs.push(Errors.validationItem("Quantity.Invalid", "Restock quantity must be > 0."));
  }
  if (typeof cmd.reference !== "string" || cmd.reference.length > 250) {
    errs.push(Errors.validationItem("Reference.Invalid", "Reference must be <= 250 chars."));
  }
  return errs;
}

export class RestockItemCommandHandler {
  public constructor(
    private readonly deps: {
  db: InventoryDb;
  clock: Clock;
},
  ) {}

  public async handle(command: RestockItemCommand): Promise<Result<void>> {
    const failures = validateRestockItem(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    return this.deps.db.runInTransaction(async (repo) => {
      const locked = await repo.getByProductIdsForUpdate([command.productId]);
      const item = locked.get(command.productId.toLowerCase());
      if (!item) {
        return Result.fail(InventoryErrors.stockItemNotFound(command.productId));
      }

      const res = item.restock(command.quantity, command.reference, this.deps.clock.utcNow());
      if (res.isFailure) {
        return Result.fail(res.error);
      }

      await repo.updateStockItem(item);
      await repo.insertMovement(res.value);
      return Result.ok();
    });
  }
}

export function registerRestockItemEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly restockItemHandler: RestockItemCommandHandler;
  },
): void {
  router.post(
    "/api/inventory/stock/:productId/restock",
    requirePermission(INVENTORY_MODIFY_PERMISSION),
    async (c) => {
      const productId = c.req.param("productId");
      if (!isValidUuid(productId)) {
        return c.body(null, 404);
      }

      const bodyResult = await parseJsonBody<{
        quantity?: number;
        reference?: string | null;
      }>(c);
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const result = await deps.restockItemHandler.handle({
        productId,
        quantity:
          typeof bodyResult.value.quantity === "number"
            ? bodyResult.value.quantity
            : Number(bodyResult.value.quantity),
        reference: bodyResult.value.reference ?? "",
      });

      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
