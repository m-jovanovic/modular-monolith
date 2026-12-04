import type { Hono } from "hono";
import { type QueryHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { GetOrderByIdQuery, OrderResponse } from "../../application/index.js";
import { ORDERS_READ_PERMISSION, ORDERS_MANAGE_PERMISSION } from "../permissions.js";

export function registerGetOrderByIdEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getOrderByIdHandler: QueryHandler<GetOrderByIdQuery, OrderResponse>;
  },
): void {
  router.get("/api/orders/:id", requirePermission(ORDERS_READ_PERMISSION), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }

    const principal = c.get("principal");
    if (!principal) return c.body(null, 401);
    const customerId = principal.permissions.has(ORDERS_MANAGE_PERMISSION) ? null : principal.userId;
    const result = await deps.getOrderByIdHandler.handle({ customerId, orderId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
