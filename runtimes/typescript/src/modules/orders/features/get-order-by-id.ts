import type { OrderItemResponse } from "./order-row.js";
import type { OrderResponse } from "./order-row.js";
import { type DbQueryExecutor } from "../../../common/database.js";
import { isValidUuid } from "../../../common/kernel.js";
import { Result } from "../../../common/domain/index.js";
import { OrderErrors } from "../domain/index.js";
import { mapOrderHead, type OrderHeadSqlRow, type OrderItemSqlRow } from "./order-row.js";
export type { OrderItemResponse, OrderResponse } from "./order-row.js";
import type { Hono } from "hono";
import { type AppHttpEnv, requirePermission, resultProblemResponse } from "../../../common/web/api-results.js";
import { ORDERS_MANAGE_PERMISSION, ORDERS_READ_PERMISSION } from "./permissions.js";

export interface GetOrderByIdQuery {
  readonly orderId: string;
  readonly customerId?: string | null;
}



export class GetOrderByIdQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetOrderByIdQuery): Promise<Result<OrderResponse>> {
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
    const headRows = await this.db.query<OrderHeadSqlRow>(headSql, [query.orderId, query.customerId ?? null]);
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
    const itemRows = await this.db.query<OrderItemSqlRow>(itemsSql, [query.orderId]);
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
  }
}

export function registerGetOrderByIdEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getOrderByIdHandler: GetOrderByIdQueryHandler;
  },
): void {
  router.get("/api/orders/:id", requirePermission(ORDERS_READ_PERMISSION), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }

    const principal = c.get("principal");
    if (!principal) return c.body(null, 401);
    const customerId = principal.permissions.has(ORDERS_MANAGE_PERMISSION) ? null : principal.userId;
    const result = await deps.getOrderByIdHandler.handle({ customerId, orderId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
