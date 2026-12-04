import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { AdjustStockCommand } from "../../application/index.js";
import { INVENTORY_MODIFY_PERMISSION } from "../permissions.js";

export function registerAdjustStockEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly adjustStockHandler: CommandHandler<AdjustStockCommand, void>;
  },
): void {
  router.put(
    "/api/inventory/stock/:productId/adjust",
    requirePermission(INVENTORY_MODIFY_PERMISSION),
    async (c) => {
      const productId = c.req.param("productId");
      if (!isValidUuid(productId)) {
        return c.body(null, 404);
      }

      const bodyResult = await parseJsonBody<{
        quantityDelta?: number;
        reorderThreshold?: number | null;
        reason?: string;
      }>(c);
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const b = bodyResult.value;
      const result = await deps.adjustStockHandler.handle({
        productId,
        quantityDelta:
          typeof b.quantityDelta === "number" ? b.quantityDelta : Number(b.quantityDelta),
        reorderThreshold:
          b.reorderThreshold === undefined || b.reorderThreshold === null
            ? null
            : Number(b.reorderThreshold),
        reason: b.reason ?? "",
      });

      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
