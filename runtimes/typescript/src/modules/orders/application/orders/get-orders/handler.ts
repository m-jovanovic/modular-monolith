import {
  type DbQueryExecutor,
  type PagedList,
  type QueryHandler,
  createPagedList,
} from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import {
  type OrderHeadSqlRow,
  type OrderItemSqlRow,
  mapOrderHead,
} from "../../abstractions/order-row.js";
import type { OrderItemResponse, OrderResponse } from "../get-order-by-id/response.js";
import type { GetOrdersQuery } from "./query.js";

export function createGetOrdersQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetOrdersQuery, PagedList<OrderResponse>> {
  return {
    async handle(query: GetOrdersQuery): Promise<Result<PagedList<OrderResponse>>> {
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
      const countRows = await db.query<{ total_count: number | string }>(countSql, [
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
      const heads = await db.query<OrderHeadSqlRow>(headsSql, [customerId, status, pageSize, offset]);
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
      const itemRows = await db.query<OrderItemSqlRow>(itemsSql, [orderIds]);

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
    },
  };
}
