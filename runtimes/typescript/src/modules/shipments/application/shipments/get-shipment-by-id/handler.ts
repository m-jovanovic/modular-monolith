import type { DbQueryExecutor, QueryHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { ShipmentErrors } from "../../../domain/index.js";
import {
  type ShipmentHeadSqlRow,
  type ShipmentItemSqlRow,
  mapShipmentHead,
} from "../../abstractions/shipment-row.js";
import type { ShipmentItemResponse, ShipmentResponse } from "../get-shipments/response.js";
import type { GetShipmentByIdQuery } from "./query.js";

export function createGetShipmentByIdQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetShipmentByIdQuery, ShipmentResponse> {
  return {
    async handle(query: GetShipmentByIdQuery): Promise<Result<ShipmentResponse>> {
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
        WHERE s.id = $1::uuid AND ($2::uuid IS NULL OR s.customer_id = $2)
      `;
      const headRows = await db.query<ShipmentHeadSqlRow>(headSql, [query.shipmentId, query.customerId ?? null]);
      const head = headRows[0];
      if (!head) {
        return Result.fail<ShipmentResponse>(ShipmentErrors.notFound(query.shipmentId));
      }

      const itemsSql = `
        SELECT
          si.shipment_id,
          si.id,
          si.product_id,
          si.sku,
          si.product_name,
          si.quantity
        FROM shipments.shipment_items si
        WHERE si.shipment_id = $1::uuid
        ORDER BY si.sku ASC
      `;
      const itemRows = await db.query<ShipmentItemSqlRow>(itemsSql, [query.shipmentId]);
      const items: ShipmentItemResponse[] = itemRows.map((r) => ({
        id: r.id,
        productId: r.product_id,
        sku: r.sku,
        productName: r.product_name,
        quantity: Number(r.quantity),
      }));

      return Result.ok(mapShipmentHead(head, items));
    },
  };
}
