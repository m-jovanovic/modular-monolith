import type { Hono } from "hono";
import type { QueryHandler } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { GetStockMovementsQuery, StockMovementResponse } from "../../application/index.js";
import { INVENTORY_READ_PERMISSION } from "../permissions.js";

export function registerGetStockMovementsEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getStockMovementsHandler: QueryHandler<
      GetStockMovementsQuery,
      readonly StockMovementResponse[]
    >;
  },
): void {
  router.get(
    "/api/inventory/movements",
    requirePermission(INVENTORY_READ_PERMISSION),
    async (c) => {
      const productId = c.req.query("productId") ?? null;
      const limitRaw = c.req.query("limit");
      const limit = limitRaw ? Number.parseInt(limitRaw, 10) : 50;

      const result = await deps.getStockMovementsHandler.handle({
        productId,
        limit: Number.isFinite(limit) ? limit : 50,
      });
      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.json(result.value, 200);
    },
  );
}
