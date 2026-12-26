import type { ShipmentItemResponse } from "./shipment-row.js";
import type { ShipmentResponse } from "./shipment-row.js";
import { type DbQueryExecutor, runTableScan } from "../../../common/database.js";
import { Result } from "../../../common/domain/index.js";
import { createPagedList, normalizePaging, type PagedList, pagingFromQuery } from "../../../common/kernel.js";
import { mapShipmentHead, type ShipmentHeadSqlRow } from "./shipment-row.js";
export type { ShipmentItemResponse, ShipmentResponse } from "./shipment-row.js";
import type { Hono } from "hono";
import { type AppHttpEnv, requirePermission, resultProblemResponse, storableQuery } from "../../../common/web/api-results.js";
import { SHIPMENTS_MANAGE_PERMISSION, SHIPMENTS_READ_PERMISSION } from "./permissions.js";

export interface GetShipmentsQuery {
  readonly customerId?: string | null;
  readonly status?: string | null;
  readonly search?: string | null;
  readonly page?: number;
  readonly pageSize?: number;
}



export class GetShipmentsQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetShipmentsQuery): Promise<Result<PagedList<ShipmentResponse>>> {
    const status = query.status && query.status.trim().length > 0 ? query.status.trim() : null;
    const { page, pageSize, offset } = normalizePaging(query.page, query.pageSize);
    const params: unknown[] = [];
    const filters: string[] = [];
    if (status !== null) {
      params.push(status);
      filters.push(`s.status = $${params.length}::varchar`);
    }
    if (query.customerId) {
      params.push(query.customerId);
      filters.push(`s.customer_id = $${params.length}::uuid`);
    }
    const search = query.search?.trim() ?? "";
    if (search !== "") {
      params.push(`%${search}%`);
      filters.push(`(s.order_number || ' ' || s.shipment_number || ' ' || s.recipient_name) COLLATE pg_c_utf8 ILIKE $${params.length}`);
    }
    const where = filters.length > 0 ? `WHERE ${filters.join(" AND ")}` : "";
    params.push(pageSize, offset);
    const limit = `LIMIT $${params.length - 1} OFFSET $${params.length}`;

    // No index serves a search, so it reads every row that the other filters leave. It does that once, for the
    // count and the page together. A page query of its own would walk the rows newest first until the page is
    // full, which is much slower than a parallel scan when few rows match.
    const foundIds = search === "" ? "" : ", array_agg(s.id ORDER BY s.created_at_utc DESC, s.id DESC) AS ids";
    const lateral = search === "" ? "" : "LATERAL ";
    const paged =
      search === ""
        ? `${where}
        ORDER BY s.created_at_utc DESC, s.id DESC
        ${limit}`
        : `WHERE s.id = ANY(ARRAY(SELECT unnest(t.ids) ${limit}))`;

    // The count, the page and each shipment's lines in one statement: one pooled connection and one round trip.
    // A page past the end still returns the count row, with NULL shipment columns.
    const sql = `
      SELECT t.total_count, p.*,
        (SELECT json_agg(json_build_object(
                  'id', si.id, 'productId', si.product_id, 'sku', si.sku,
                  'productName', si.product_name, 'quantity', si.quantity
                ) ORDER BY si.sku)
         FROM shipments.shipment_items si
         WHERE si.shipment_id = p.id) AS items
      FROM (
        SELECT COUNT(*)::int AS total_count${foundIds}
        FROM shipments.shipments s
        ${where}
      ) t
      LEFT JOIN ${lateral}(
        SELECT
          s.id,
          s.shipment_number,
          s.order_id,
          s.order_number,
          s.recipient_name,
          s.shipping_street,
          s.shipping_city,
          s.shipping_country,
          s.shipping_postal_code,
          s.status,
          s.carrier,
          s.tracking_code,
          s.created_at_utc,
          s.dispatched_at_utc,
          s.delivered_at_utc
        FROM shipments.shipments s
        ${paged}
      ) p ON true
      ORDER BY p.created_at_utc DESC, p.id DESC
    `;
    const read = () => this.db.query<ShipmentHeadSqlRow & { total_count: number; items: ShipmentItemResponse[] | null }>(sql, params);
    const rows = await (search !== "" && !query.customerId ? runTableScan(read) : read());
    const totalCount = Number(rows[0]?.total_count ?? 0);
    const items = rows.filter((r) => r.id !== null).map((r) => mapShipmentHead(r, r.items ?? []));
    return Result.ok(createPagedList(items, page, pageSize, totalCount));
  }
}

export function registerGetShipmentsEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getShipmentsHandler: GetShipmentsQueryHandler;
  },
): void {
  router.get("/api/shipments", requirePermission(SHIPMENTS_READ_PERMISSION), storableQuery(), async (c) => {
    const status = c.req.query("status") ?? null;
    const principal = c.get("principal");
    if (!principal) return c.body(null, 401);
    const customerId = principal.permissions.has(SHIPMENTS_MANAGE_PERMISSION) ? null : principal.userId;
    const result = await deps.getShipmentsHandler.handle({
      customerId,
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
