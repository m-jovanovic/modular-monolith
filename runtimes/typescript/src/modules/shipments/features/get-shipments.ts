import type { ShipmentItemResponse } from "./shipment-row.js";
import type { ShipmentResponse } from "./shipment-row.js";
import type { DbQueryExecutor } from "../../../common/application/index.js";
import { Result } from "../../../common/domain/index.js";
import { mapShipmentHead, type ShipmentHeadSqlRow, type ShipmentItemSqlRow } from "./shipment-row.js";
export type { ShipmentItemResponse, ShipmentResponse } from "./shipment-row.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, requirePermission, resultProblemResponse } from "../../../common/presentation/index.js";
import { SHIPMENTS_MANAGE_PERMISSION, SHIPMENTS_READ_PERMISSION } from "./permissions.js";

export interface GetShipmentsQuery {
  readonly customerId?: string | null;
  readonly status?: string | null;
}



export class GetShipmentsQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetShipmentsQuery): Promise<Result<readonly ShipmentResponse[]>> {
    const status = query.status && query.status.trim().length > 0 ? query.status.trim() : null;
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
      ORDER BY s.created_at_utc DESC
      LIMIT 100
    `;
    const heads = await this.db.query<ShipmentHeadSqlRow>(headSql, [status, query.customerId ?? null]);
    if (heads.length === 0) {
      return Result.ok([]);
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
      heads.map((h) => mapShipmentHead(h, byShipment.get(h.id.toLowerCase()) ?? [])),
    );
  }
}

export function registerGetShipmentsEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getShipmentsHandler: GetShipmentsQueryHandler;
  },
): void {
  router.get("/api/shipments", requirePermission(SHIPMENTS_READ_PERMISSION), async (c) => {
    const status = c.req.query("status") ?? null;
    const principal = c.get("principal");
    if (!principal) return c.body(null, 401);
    const customerId = principal.permissions.has(SHIPMENTS_MANAGE_PERMISSION) ? null : principal.userId;
    const result = await deps.getShipmentsHandler.handle({ customerId, status });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
