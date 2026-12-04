import type { Hono } from "hono";
import type { CommandHandler } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { CreateProductCommand } from "../../application/index.js";
import { CATALOG_MODIFY_PERMISSION } from "../permissions.js";

export function registerCreateProductEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly createProductHandler: CommandHandler<CreateProductCommand, string>;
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
