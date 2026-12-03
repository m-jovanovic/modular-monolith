import { Hono } from "hono";
import {
  type CommandHandler,
  type PagedList,
  type QueryHandler,
  isValidUuid,
} from "../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../common/presentation/index.js";
import type {
  CancelOrderCommand,
  GetOrderByIdQuery,
  GetOrdersOverviewQuery,
  GetOrdersQuery,
  OrderResponse,
  OrdersOverviewResponse,
  PlaceOrderCommand,
  PlaceOrderLineRequest,
} from "../application/index.js";

export interface OrdersEndpointsDeps {
  readonly placeOrderHandler: CommandHandler<PlaceOrderCommand, string>;
  readonly getOrdersHandler: QueryHandler<GetOrdersQuery, PagedList<OrderResponse>>;
  readonly getOrderByIdHandler: QueryHandler<GetOrderByIdQuery, OrderResponse>;
  readonly getOrdersOverviewHandler: QueryHandler<GetOrdersOverviewQuery, OrdersOverviewResponse>;
  readonly cancelOrderHandler: CommandHandler<CancelOrderCommand, void>;
}

export function createOrdersRouter(deps: OrdersEndpointsDeps): Hono<OrbitHttpEnv> {
  const router = new Hono<OrbitHttpEnv>();

  router.post("/api/orders", requirePermission("orders:create"), async (c) => {
    const principal = c.get("principal");
    if (!principal || !isValidUuid(principal.userId)) {
      return c.body(null, 401);
    }

    const bodyResult = await parseJsonBody<{
      recipientName?: string | null;
      shippingStreet?: string;
      shippingCity?: string;
      shippingCountry?: string;
      shippingPostalCode?: string;
      items?: Array<{ productId?: string; quantity?: number }>;
    }>(c);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const b = bodyResult.value;
    const lines: PlaceOrderLineRequest[] = Array.isArray(b.items)
      ? b.items.map((item) => ({
          productId: item?.productId ?? "",
          quantity: typeof item?.quantity === "number" ? item.quantity : Number(item?.quantity),
        }))
      : [];

    const result = await deps.placeOrderHandler.handle({
      customerId: principal.userId,
      fallbackEmail: principal.email,
      fallbackCustomerName: b.recipientName ?? null,
      shippingStreet: b.shippingStreet ?? "",
      shippingCity: b.shippingCity ?? "",
      shippingCountry: b.shippingCountry ?? "",
      shippingPostalCode: b.shippingPostalCode ?? "",
      items: lines,
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }

    return c.json({ orderId: result.value }, 201, {
      Location: `/api/orders/${result.value}`,
    });
  });

  router.get("/api/orders", requirePermission("orders:read"), async (c) => {
    const principal = c.get("principal");
    if (!principal || !isValidUuid(principal.userId)) {
      return c.body(null, 401);
    }

    const mineOnlyRaw = (c.req.query("mineOnly") ?? "").trim().toLowerCase();
    const mineOnly = mineOnlyRaw === "true" || mineOnlyRaw === "1";
    const canManageAll = principal.permissions.has("orders:manage");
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

  router.get("/api/orders/overview", requirePermission("orders:read"), async (c) => {
    const result = await deps.getOrdersOverviewHandler.handle({});
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });

  router.get("/api/orders/:id", requirePermission("orders:read"), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }

    const result = await deps.getOrderByIdHandler.handle({ orderId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });

  router.post("/api/orders/:id/cancel", requirePermission("orders:create"), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }

    const bodyResult = await parseJsonBody<{ reason?: string | null }>(c, true);
    if (bodyResult.isFailure) {
      return resultProblemResponse(c, bodyResult);
    }

    const result = await deps.cancelOrderHandler.handle({
      orderId: id,
      reason: bodyResult.value.reason ?? "Cancelled via API",
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.body(null, 204);
  });

  return router;
}
