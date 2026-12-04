import type { Hono } from "hono";
import {
  type PagedList,
  type QueryHandler,
  isValidUuid,
} from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { GetOrdersQuery, OrderResponse } from "../../application/index.js";
import { ORDERS_MANAGE_PERMISSION, ORDERS_READ_PERMISSION } from "../permissions.js";

export function registerGetOrdersEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getOrdersHandler: QueryHandler<GetOrdersQuery, PagedList<OrderResponse>>;
  },
): void {
  router.get("/api/orders", requirePermission(ORDERS_READ_PERMISSION), async (c) => {
    const principal = c.get("principal");
    if (!principal || !isValidUuid(principal.userId)) {
      return c.body(null, 401);
    }

    const mineOnlyRaw = (c.req.query("mineOnly") ?? "").trim().toLowerCase();
    const mineOnly = mineOnlyRaw === "true" || mineOnlyRaw === "1";
    const canManageAll = principal.permissions.has(ORDERS_MANAGE_PERMISSION);
    const filterCustomerId = mineOnly || !canManageAll ? principal.userId : null;

    const status = c.req.query("status") ?? null;
    const pageRaw = c.req.query("page");
    const pageSizeRaw = c.req.query("pageSize");
    const page = pageRaw ? Number.parseInt(pageRaw, 10) : 1;
    const pageSize = pageSizeRaw ? Number.parseInt(pageSizeRaw, 10) : 25;

    const result = await deps.getOrdersHandler.handle({
      customerId: filterCustomerId,
      status,
      page: Number.isFinite(page) ? page : 1,
      pageSize: Number.isFinite(pageSize) ? pageSize : 25,
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
