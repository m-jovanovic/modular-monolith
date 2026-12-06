import { createPagedList, isValidUuid, type PagedList } from "../../../common/kernel.js";
import { type DbQueryExecutor } from "../../../common/database.js";
import { Result } from "../../../common/domain/index.js";
import { mapOrderHead, type OrderHeadSqlRow, type OrderItemSqlRow } from "./order-row.js";
import type { OrderItemResponse, OrderResponse } from "./get-order-by-id.js";
import type { Hono } from "hono";
import { type AppHttpEnv, requirePermission, resultProblemResponse } from "../../../common/web/api-results.js";
import { ORDERS_MANAGE_PERMISSION, ORDERS_READ_PERMISSION } from "./permissions.js";

export interface GetOrdersQuery {
  readonly customerId?: string | null;
  readonly status?: string | null;
  readonly page?: number;
  readonly pageSize?: number;
}

export class GetOrdersQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetOrdersQuery): Promise<Result<PagedList<OrderResponse>>> {
    const page = Math.max(1, Math.trunc(query.page ?? 1));
    const pageSize = Math.min(100, Math.max(1, Math.trunc(query.pageSize ?? 25)));
    const offset = (page - 1) * pageSize;

    const customerId =
      query.customerId && query.customerId.trim().length > 0 ? query.customerId.trim() : null;
    const status = query.status && query.status.trim().length > 0 ? query.status.trim() : null;

    const countSql = `
      SELECT COUNT(*)::int AS total_count
      FROM orders.orders o
      WHERE ($1::uuid IS NULL OR o.customer_id = $1::uuid)
        AND ($2::varchar IS NULL OR o.status = $2::varchar)
    `;
    const countRows = await this.db.query<{ total_count: number | string }>(countSql, [
      customerId,
      status,
    ]);
    const totalCount = Number(countRows[0]?.total_count ?? 0);

    const headsSql = `
      SELECT
        o.id,
        o.order_number,
        o.customer_id,
        o.customer_name,
        o.customer_email,
        o.shipping_street,
        o.shipping_city,
        o.shipping_country,
        o.shipping_postal_code,
        o.currency,
        o.total_amount,
        o.status,
        o.carrier,
        o.tracking_code,
        o.rejection_reason,
        o.cancellation_reason,
        o.created_at_utc,
        o.updated_at_utc
      FROM orders.orders o
      WHERE ($1::uuid IS NULL OR o.customer_id = $1::uuid)
        AND ($2::varchar IS NULL OR o.status = $2::varchar)
      ORDER BY o.created_at_utc DESC
      LIMIT $3 OFFSET $4
    `;
    const heads = await this.db.query<OrderHeadSqlRow>(headsSql, [customerId, status, pageSize, offset]);
    if (heads.length === 0) {
      return Result.ok(createPagedList([], page, pageSize, totalCount));
    }

    const orderIds = heads.map((h) => h.id);
    const itemsSql = `
      SELECT
        oi.order_id,
        oi.id,
        oi.product_id,
        oi.sku,
        oi.product_name,
        oi.quantity,
        oi.unit_price,
        oi.line_total
      FROM orders.order_items oi
      WHERE oi.order_id = ANY($1::uuid[])
      ORDER BY oi.sku ASC
    `;
    const itemRows = await this.db.query<OrderItemSqlRow>(itemsSql, [orderIds]);

    const byOrder = new Map<string, OrderItemResponse[]>();
    for (const r of itemRows) {
      const key = r.order_id.toLowerCase();
      const list = byOrder.get(key) ?? [];
      list.push({
        id: r.id,
        productId: r.product_id,
        sku: r.sku,
        productName: r.product_name,
        quantity: Number(r.quantity),
        unitPrice: Number(r.unit_price),
        lineTotal: Number(r.line_total),
      });
      byOrder.set(key, list);
    }

    const items = heads.map((h) => mapOrderHead(h, byOrder.get(h.id.toLowerCase()) ?? []));
    return Result.ok(createPagedList(items, page, pageSize, totalCount));
  }
}

export function registerGetOrdersEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getOrdersHandler: GetOrdersQueryHandler;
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
