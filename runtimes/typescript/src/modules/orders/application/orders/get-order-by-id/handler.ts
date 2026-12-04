import type { DbQueryExecutor, QueryHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { OrderErrors } from "../../../domain/index.js";
import {
  type OrderHeadSqlRow,
  type OrderItemSqlRow,
  mapOrderHead,
} from "../../abstractions/order-row.js";
import type { GetOrderByIdQuery } from "./query.js";
import type { OrderItemResponse, OrderResponse } from "./response.js";

export function createGetOrderByIdQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetOrderByIdQuery, OrderResponse> {
  return {
    async handle(query: GetOrderByIdQuery): Promise<Result<OrderResponse>> {
      const headSql = `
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
        WHERE o.id = $1::uuid AND ($2::uuid IS NULL OR o.customer_id = $2::uuid)
      `;
      const headRows = await db.query<OrderHeadSqlRow>(headSql, [query.orderId, query.customerId ?? null]);
      const head = headRows[0];
      if (!head) {
        return Result.fail<OrderResponse>(OrderErrors.notFound(query.orderId));
      }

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
        WHERE oi.order_id = $1::uuid
        ORDER BY oi.sku ASC
      `;
      const itemRows = await db.query<OrderItemSqlRow>(itemsSql, [query.orderId]);
      const items: OrderItemResponse[] = itemRows.map((r) => ({
        id: r.id,
        productId: r.product_id,
        sku: r.sku,
        productName: r.product_name,
        quantity: Number(r.quantity),
        unitPrice: Number(r.unit_price),
        lineTotal: Number(r.line_total),
      }));

      return Result.ok(mapOrderHead(head, items));
    },
  };
}
