import { createPagedList, isValidUuid, normalizePaging, type PagedList, pagingFromQuery } from "../../../common/kernel.js";
import { type DbQueryExecutor, runTableScan } from "../../../common/database.js";
import { Result } from "../../../common/domain/index.js";
import { mapOrderRow, orderItemsJson, type OrderSqlRow } from "./order-row.js";
import type { OrderResponse } from "./get-order-by-id.js";
import type { Hono } from "hono";
import { type AppHttpEnv, requirePermission, resultProblemResponse, storableQuery } from "../../../common/web/api-results.js";
import { ORDERS_MANAGE_PERMISSION, ORDERS_READ_PERMISSION } from "./permissions.js";

export interface GetOrdersQuery {
  readonly customerId?: string | null;
  readonly status?: string | null;
  readonly search?: string | null;
  readonly page?: number;
  readonly pageSize?: number;
}

export class GetOrdersQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetOrdersQuery): Promise<Result<PagedList<OrderResponse>>> {
    const { page, pageSize, offset } = normalizePaging(query.page, query.pageSize);

    const customerId =
      query.customerId && query.customerId.trim().length > 0 ? query.customerId.trim() : null;
    const status = query.status && query.status.trim().length > 0 ? query.status.trim() : null;
    const search = query.search?.trim() ?? "";
    const params: unknown[] = [customerId, status, pageSize, offset];
    let where = `WHERE ($1::uuid IS NULL OR o.customer_id = $1::uuid)
          AND ($2::varchar IS NULL OR o.status = $2::varchar)`;
    if (search !== "") {
      params.push(`%${search}%`);
      where += " AND (o.order_number || ' ' || o.customer_name || ' ' || o.customer_email) COLLATE pg_c_utf8 ILIKE $5";
    }

    // No index serves a search, so it reads every row that the other filters leave. It does that once, for the
    // count and the page together. A page query of its own would walk the rows newest first until the page is
    // full, which is much slower than a parallel scan when few rows match.
    const foundIds = search === "" ? "" : ", array_agg(o.id ORDER BY o.created_at_utc DESC, o.id DESC) AS ids";
    const lateral = search === "" ? "" : "LATERAL ";
    const paged =
      search === ""
        ? `${where}
        ORDER BY o.created_at_utc DESC, o.id DESC
        LIMIT $3 OFFSET $4`
        : `WHERE o.id = ANY(ARRAY(SELECT unnest(t.ids) LIMIT $3 OFFSET $4))`;

    // The count, the page and each order's lines in one statement: one round trip and one snapshot. A page
    // past the end still returns the count row, with NULL order columns.
    const sql = `
      SELECT t.total_count, p.*, ${orderItemsJson("p.id")} AS items
      FROM (
        SELECT COUNT(*)::int AS total_count${foundIds}
        FROM orders.orders o
        ${where}
      ) t
      LEFT JOIN ${lateral}(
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
        ${paged}
      ) p ON true
      ORDER BY p.created_at_utc DESC, p.id DESC
    `;
    const read = () => this.db.query<OrderSqlRow & { total_count: number }>(sql, params);
    const rows = await (search !== "" && !customerId ? runTableScan(read) : read());
    const totalCount = Number(rows[0]?.total_count ?? 0);
    const items = rows.filter((r) => r.id !== null).map(mapOrderRow);
    return Result.ok(createPagedList(items, page, pageSize, totalCount));
  }
}

export function registerGetOrdersEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getOrdersHandler: GetOrdersQueryHandler;
  },
): void {
  router.get("/api/orders", requirePermission(ORDERS_READ_PERMISSION), storableQuery(), async (c) => {
    const principal = c.get("principal");
    if (!principal || !isValidUuid(principal.userId)) {
      return c.body(null, 401);
    }

    const mineOnlyRaw = (c.req.query("mineOnly") ?? "").trim().toLowerCase();
    const mineOnly = mineOnlyRaw === "true" || mineOnlyRaw === "1";
    const canManageAll = principal.permissions.has(ORDERS_MANAGE_PERMISSION);
    const filterCustomerId = mineOnly || !canManageAll ? principal.userId : null;

    const status = c.req.query("status") ?? null;

    const result = await deps.getOrdersHandler.handle({
      customerId: filterCustomerId,
      status,
      search: c.req.query("search") ?? null,
      ...pagingFromQuery((name) => c.req.query(name)),
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
