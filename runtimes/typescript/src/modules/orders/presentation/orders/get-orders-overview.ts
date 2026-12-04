import type { Hono } from "hono";
import type { QueryHandler } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { GetOrdersOverviewQuery, OrdersOverviewResponse } from "../../application/index.js";
import { ORDERS_MANAGE_PERMISSION, ORDERS_READ_PERMISSION } from "../permissions.js";

export function registerGetOrdersOverviewEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getOrdersOverviewHandler: QueryHandler<
      GetOrdersOverviewQuery,
      OrdersOverviewResponse
    >;
  },
): void {
  router.get("/api/orders/overview", requirePermission(ORDERS_READ_PERMISSION), async (c) => {
    const principal = c.get("principal");
    if (!principal) return c.body(null, 401);
    const customerId = principal.permissions.has(ORDERS_MANAGE_PERMISSION) ? null : principal.userId;
    const result = await deps.getOrdersOverviewHandler.handle({ customerId });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
