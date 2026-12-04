import type { Hono } from "hono";
import { type QueryHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { GetStockByProductQuery, StockItemResponse } from "../../application/index.js";

export function registerGetStockByProductEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getStockByProductHandler: QueryHandler<GetStockByProductQuery, StockItemResponse>;
  },
): void {
  router.get("/api/inventory/stock/:productId", async (c) => {
    const productId = c.req.param("productId");
    if (!isValidUuid(productId)) {
      return c.body(null, 404);
    }

    const result = await deps.getStockByProductHandler.handle({ productId });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
