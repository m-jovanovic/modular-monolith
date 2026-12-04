import type { Hono } from "hono";
import type { QueryHandler } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { GetStockItemsQuery, StockItemResponse } from "../../application/index.js";

export function registerGetStockItemsEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getStockItemsHandler: QueryHandler<GetStockItemsQuery, readonly StockItemResponse[]>;
  },
): void {
  router.get("/api/inventory/stock", async (c) => {
    const lowStockRaw = (c.req.query("lowStockOnly") ?? "false").trim().toLowerCase();
    const lowStockOnly = lowStockRaw === "true" || lowStockRaw === "1";

    const result = await deps.getStockItemsHandler.handle({ lowStockOnly });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
