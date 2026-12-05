import { CatalogDb } from "../database/catalog-db.js";
import { type Clock, isValidUuid } from "../../../common/application/index.js";
import { type DomainError, Errors, Result } from "../../../common/domain/index.js";
import { SLUG_OR_SKU_REGEX } from "./validation.js";
import { CatalogErrors, Product } from "../domain/index.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../common/presentation/index.js";
import { CATALOG_MODIFY_PERMISSION } from "./permissions.js";

export interface CreateProductCommand {
  readonly categoryId: string;
  readonly sku: string;
  readonly name: string;
  readonly description: string;
  readonly unitPrice: number;
  readonly currency: string;
  readonly weightGrams: number;
  readonly initialStockQuantity: number;
  readonly reorderThreshold: number;
  readonly publishImmediately: boolean;
}

export function validateCreateProduct(cmd: CreateProductCommand): readonly DomainError[] {
  const errors: DomainError[] = [];
  if (!isValidUuid(cmd.categoryId)) {
    errors.push(Errors.validationItem("CategoryId.Invalid", "A valid categoryId UUID is required."));
  }
  if (
    typeof cmd.sku !== "string" ||
    cmd.sku.trim().length === 0 ||
    cmd.sku.length > 40 ||
    !SLUG_OR_SKU_REGEX.test(cmd.sku)
  ) {
    errors.push(
      Errors.validationItem(
        "Sku.Invalid",
        "SKU is required, max 40 chars, and may only contain alphanumeric characters and hyphens.",
      ),
    );
  }
  if (typeof cmd.name !== "string" || cmd.name.trim().length === 0 || cmd.name.length > 200) {
    errors.push(
      Errors.validationItem("Name.Invalid", "Product name is required and must be <= 200 characters."),
    );
  }
  if (typeof cmd.description !== "string" || cmd.description.length > 2000) {
    errors.push(
      Errors.validationItem("Description.Invalid", "Product description must be <= 2000 characters."),
    );
  }
  if (typeof cmd.unitPrice !== "number" || !Number.isFinite(cmd.unitPrice) || cmd.unitPrice <= 0) {
    errors.push(Errors.validationItem("UnitPrice.Invalid", "Unit price must be greater than 0."));
  }
  if (typeof cmd.currency !== "string" || cmd.currency.trim().length !== 3) {
    errors.push(Errors.validationItem("Currency.Invalid", "Currency must be a 3-letter ISO code."));
  }
  if (typeof cmd.weightGrams !== "number" || !Number.isInteger(cmd.weightGrams) || cmd.weightGrams <= 0) {
    errors.push(Errors.validationItem("WeightGrams.Invalid", "WeightGrams must be a positive integer."));
  }
  if (
    typeof cmd.initialStockQuantity !== "number" ||
    !Number.isInteger(cmd.initialStockQuantity) ||
    cmd.initialStockQuantity < 0
  ) {
    errors.push(
      Errors.validationItem("InitialStockQuantity.Invalid", "InitialStockQuantity must be >= 0."),
    );
  }
  if (
    typeof cmd.reorderThreshold !== "number" ||
    !Number.isInteger(cmd.reorderThreshold) ||
    cmd.reorderThreshold < 0
  ) {
    errors.push(Errors.validationItem("ReorderThreshold.Invalid", "ReorderThreshold must be >= 0."));
  }
  return errors;
}

export class CreateProductCommandHandler {
  public constructor(
    private readonly deps: {
  db: CatalogDb;
  clock: Clock;
},
  ) {}

  public async handle(command: CreateProductCommand): Promise<Result<string>> {
    const failures = validateCreateProduct(command);
    if (failures.length > 0) {
      return Result.fail<string>(Errors.validation(failures));
    }

    const normalizedSku = command.sku.trim().toUpperCase();
    return this.deps.db.runInTransaction(async ({ categories, products }) => {
      const category = await categories.getById(command.categoryId);
      if (!category) {
        return Result.fail<string>(CatalogErrors.categoryNotFound(command.categoryId));
      }

      if (await products.existsBySku(normalizedSku)) {
        return Result.fail<string>(CatalogErrors.duplicateSku(normalizedSku));
      }

      const now = this.deps.clock.utcNow();
      const draftResult = Product.createDraft({
        categoryId: command.categoryId,
        sku: normalizedSku,
        name: command.name,
        description: command.description,
        unitPrice: command.unitPrice,
        currency: command.currency,
        weightGrams: command.weightGrams,
        initialStockQuantity: command.initialStockQuantity,
        reorderThreshold: command.reorderThreshold,
        createdAtUtc: now,
      });

      if (draftResult.isFailure) {
        return Result.fail<string>(draftResult.error);
      }

      const product = draftResult.value;
      if (command.publishImmediately) {
        const pubResult = product.publish(now);
        if (pubResult.isFailure) {
          return Result.fail<string>(pubResult.error);
        }
      }

      await products.insert(product);
      return Result.ok(product.id);
    });
  }
}

export function registerCreateProductEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly createProductHandler: CreateProductCommandHandler;
  },
): void {
  router.post("/api/catalog/products", requirePermission(CATALOG_MODIFY_PERMISSION), async (c) => {
    const bodyResult = await parseJsonBody<{
      categoryId?: string;
      sku?: string;
      name?: string;
      description?: string | null;
      unitPrice?: number;
      currency?: string | null;
      weightGrams?: number;
      initialStockQuantity?: number;
      reorderThreshold?: number;
      publishImmediately?: boolean;
    }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const b = bodyResult.value;
    const result = await deps.createProductHandler.handle({
      categoryId: b.categoryId ?? "",
      sku: b.sku ?? "",
      name: b.name ?? "",
      description: b.description ?? "",
      unitPrice: typeof b.unitPrice === "number" ? b.unitPrice : Number(b.unitPrice),
      currency: b.currency ?? "USD",
      weightGrams: typeof b.weightGrams === "number" ? b.weightGrams : Number(b.weightGrams),
      initialStockQuantity:
        b.initialStockQuantity === undefined ? 0 : Number(b.initialStockQuantity),
      reorderThreshold: b.reorderThreshold === undefined ? 5 : Number(b.reorderThreshold),
      publishImmediately: b.publishImmediately ?? true,
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }

    return c.json({ productId: result.value }, 201, {
      Location: `/api/catalog/products/${result.value}`,
    });
  });
}
