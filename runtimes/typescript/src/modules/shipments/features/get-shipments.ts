import type { ShipmentItemResponse } from "./shipment-row.js";
import type { ShipmentResponse } from "./shipment-row.js";
import type { DbQueryExecutor } from "../../../common/database.js";
import { Result } from "../../../common/domain/index.js";
import { createPagedList, normalizePaging, type PagedList, pagingFromQuery } from "../../../common/kernel.js";
import { mapShipmentHead, type ShipmentHeadSqlRow, type ShipmentItemSqlRow } from "./shipment-row.js";
export type { ShipmentItemResponse, ShipmentResponse } from "./shipment-row.js";
import type { Hono } from "hono";
import { type AppHttpEnv, requirePermission, resultProblemResponse } from "../../../common/web/api-results.js";
import { SHIPMENTS_MANAGE_PERMISSION, SHIPMENTS_READ_PERMISSION } from "./permissions.js";

export interface GetShipmentsQuery {
  readonly customerId?: string | null;
  readonly status?: string | null;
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
    const countRows = await this.db.query<{ total: number | string }>(
      `SELECT COUNT(*)::int AS total
       FROM shipments.shipments s
       WHERE ($1::varchar IS NULL OR s.status = $1::varchar) AND ($2::uuid IS NULL OR s.customer_id = $2)`,
      [status, query.customerId ?? null],
    );
    const totalCount = Number(countRows[0]?.total ?? 0);
    const headSql = `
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
      WHERE ($1::varchar IS NULL OR s.status = $1::varchar) AND ($2::uuid IS NULL OR s.customer_id = $2)
      ORDER BY s.created_at_utc DESC, s.id DESC
      LIMIT $3 OFFSET $4
    `;
    const heads = await this.db.query<ShipmentHeadSqlRow>(headSql, [status, query.customerId ?? null, pageSize, offset]);
    if (heads.length === 0) {
      return Result.ok(createPagedList<ShipmentResponse>([], page, pageSize, totalCount));
    }

    const shipmentIds = heads.map((h) => h.id);
    const itemsSql = `
      SELECT
        si.shipment_id,
        si.id,
        si.product_id,
        si.sku,
        si.product_name,
        si.quantity
      FROM shipments.shipment_items si
      WHERE si.shipment_id = ANY($1::uuid[])
      ORDER BY si.sku ASC
    `;
    const itemRows = await this.db.query<ShipmentItemSqlRow>(itemsSql, [shipmentIds]);

    const byShipment = new Map<string, ShipmentItemResponse[]>();
    for (const r of itemRows) {
      const key = r.shipment_id.toLowerCase();
      const list = byShipment.get(key) ?? [];
      list.push({
        id: r.id,
        productId: r.product_id,
        sku: r.sku,
        productName: r.product_name,
        quantity: Number(r.quantity),
      });
      byShipment.set(key, list);
    }

    return Result.ok(
      createPagedList(
        heads.map((h) => mapShipmentHead(h, byShipment.get(h.id.toLowerCase()) ?? [])),
        page,
        pageSize,
        totalCount,
      ),
    );
  }
}

export function registerGetShipmentsEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getShipmentsHandler: GetShipmentsQueryHandler;
  },
): void {
  router.get("/api/shipments", requirePermission(SHIPMENTS_READ_PERMISSION), async (c) => {
    const status = c.req.query("status") ?? null;
    const principal = c.get("principal");
    if (!principal) return c.body(null, 401);
    const customerId = principal.permissions.has(SHIPMENTS_MANAGE_PERMISSION) ? null : principal.userId;
    const result = await deps.getShipmentsHandler.handle({
      customerId,
      status,
      ...pagingFromQuery((name) => c.req.query(name)),
    });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
