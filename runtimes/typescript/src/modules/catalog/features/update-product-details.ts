import { CatalogDb } from "../database/catalog-db.js";
import { type Clock, isValidUuid } from "../../../common/application/index.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { CatalogErrors } from "../domain/index.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../common/presentation/index.js";
import { CATALOG_MODIFY_PERMISSION } from "./permissions.js";

export interface UpdateProductDetailsCommand {
  readonly productId: string;
  readonly name: string;
  readonly description: string;
  readonly weightGrams: number;
}

export function validateUpdateProductDetails(
  cmd: UpdateProductDetailsCommand,
): readonly DomainError[] {
  const errs: DomainError[] = [];
  if (!isValidUuid(cmd.productId)) {
    errs.push(Errors.validationItem("ProductId.Invalid", "Valid productId is required."));
  }
  if (typeof cmd.name !== "string" || cmd.name.trim().length === 0 || cmd.name.length > 200) {
    errs.push(Errors.validationItem("Name.Invalid", "Name is required (max 200 chars)."));
  }
  if (typeof cmd.description !== "string" || cmd.description.length > 2000) {
    errs.push(Errors.validationItem("Description.Invalid", "Description max 2000 chars."));
  }
  if (typeof cmd.weightGrams !== "number" || !Number.isInteger(cmd.weightGrams) || cmd.weightGrams <= 0) {
    errs.push(Errors.validationItem("WeightGrams.Invalid", "WeightGrams must be > 0."));
  }
  return errs;
}

export class UpdateProductDetailsCommandHandler {
  public constructor(
    private readonly deps: {
  db: CatalogDb;
  clock: Clock;
},
  ) {}

  public async handle(command: UpdateProductDetailsCommand): Promise<Result<void>> {
    const failures = validateUpdateProductDetails(command);
    if (failures.length > 0) {
      return Result.fail<void>(Errors.validation(failures));
    }

    return this.deps.db.runInTransaction(async ({ products }) => {
      const product = await products.getById(command.productId);
      if (!product) {
        return Result.fail(CatalogErrors.productNotFound(command.productId));
      }

      const res = product.updateDetails(
        command.name,
        command.description,
        command.weightGrams,
        this.deps.clock.utcNow(),
      );
      if (res.isFailure) {
        return res;
      }

      await products.update(product);
      return Result.ok();
    });
  }
}

export function registerUpdateProductDetailsEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly updateProductDetailsHandler: UpdateProductDetailsCommandHandler;
  },
): void {
  router.put(
    "/api/catalog/products/:id",
    requirePermission(CATALOG_MODIFY_PERMISSION),
    async (c) => {
      const id = c.req.param("id");
      if (!isValidUuid(id)) {
        return c.body(null, 404);
      }

      const bodyResult = await parseJsonBody<{
        name?: string;
        description?: string | null;
        weightGrams?: number;
      }>(c);
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const result = await deps.updateProductDetailsHandler.handle({
        productId: id,
        name: bodyResult.value.name ?? "",
        description: bodyResult.value.description ?? "",
        weightGrams:
          typeof bodyResult.value.weightGrams === "number"
            ? bodyResult.value.weightGrams
            : Number(bodyResult.value.weightGrams),
      });

      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
