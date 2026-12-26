import { CatalogDb } from "../database/catalog-db.js";
import { type Clock, Validator } from "../../../common/kernel.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import type { Hono } from "hono";
import { type AppHttpEnv, noContent, parseJsonBody, requirePermission, resultProblemResponse, uuidParam } from "../../../common/web/api-results.js";
import { CATALOG_MODIFY_PERMISSION } from "./permissions.js";

export interface UpdateProductDetailsCommand {
  readonly productId: string;
  readonly name: string;
  readonly description: string;
  readonly weightGrams: number;
}

export function validateUpdateProductDetails(cmd: UpdateProductDetailsCommand): readonly DomainError[] {
  const v = new Validator();
  v.notEmptyUuid("ProductId", cmd.productId);
  v.notEmpty("Name", cmd.name).maxLength("Name", cmd.name, 200);
  v.maxLength("Description", cmd.description, 2000);
  v.greaterThan("WeightGrams", cmd.weightGrams, 0);
  return v.errors;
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

    return this.deps.db.changeProduct(command.productId, (product) =>
      product.updateDetails(command.name, command.description, command.weightGrams, this.deps.clock()),
    );
  }
}

export function registerUpdateProductDetailsEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly updateProductDetailsHandler: UpdateProductDetailsCommandHandler;
  },
): void {
  router.put(
    "/api/catalog/products/:id",
    requirePermission(CATALOG_MODIFY_PERMISSION),
    uuidParam("id"),
    async (c) => {
      const id = c.req.param("id");
      const bodyResult = await parseJsonBody<{
        name?: string;
        description?: string | null;
        weightGrams?: number;
      }>(c, { name: "string", description: "string", weightGrams: "integer" });
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const result = await deps.updateProductDetailsHandler.handle({
        productId: id,
        name: bodyResult.value.name ?? "",
        description: bodyResult.value.description ?? "",
        weightGrams: bodyResult.value.weightGrams ?? 0,
      });

      return noContent(c, result);
    },
  );
}
