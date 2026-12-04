import type { Hono } from "hono";
import { type QueryHandler } from "../../../../common/application/index.js";
import { type OrbitHttpEnv, requirePermission, resultProblemResponse } from "../../../../common/presentation/index.js";
import type { GetPurchaseOrdersQuery, PurchaseOrderResponse } from "../../application/index.js";
import { INVENTORY_MODIFY_PERMISSION } from "../permissions.js";

export function registerGetPurchaseOrdersEndpoint(
  router: Hono<OrbitHttpEnv>,
  handler: QueryHandler<GetPurchaseOrdersQuery, readonly PurchaseOrderResponse[]>,
): void {
  router.get("/api/inventory/purchase-orders", requirePermission(INVENTORY_MODIFY_PERMISSION), async (c) => {
    const result = await handler.handle({});
    if (result.isFailure) return resultProblemResponse(c, result);
    return c.json(result.value);
  });
}
