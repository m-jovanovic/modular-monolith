import type { DbQueryExecutor, QueryHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { GetOrdersOverviewQuery } from "./query.js";
import type { OrdersOverviewResponse } from "./response.js";

interface OverviewSqlRow extends Record<string, unknown> {
  total_orders: number | string;
  pending_stock_count: number | string;
  confirmed_count: number | string;
  shipped_count: number | string;
  delivered_count: number | string;
  rejected_or_cancelled_count: number | string;
  confirmed_revenue: number | string;
}

export function createGetOrdersOverviewQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetOrdersOverviewQuery, OrdersOverviewResponse> {
  return {
    async handle(query: GetOrdersOverviewQuery): Promise<Result<OrdersOverviewResponse>> {
      const sql = `
        SELECT
          COUNT(*)::int AS total_orders,
          COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_stock_count,
          COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count,
          COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count,
          COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count,
          COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int AS rejected_or_cancelled_count,
          COALESCE(SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')), 0) AS confirmed_revenue
        FROM orders.orders
        WHERE ($1::uuid IS NULL OR customer_id = $1)
      `;
      const rows = await db.query<OverviewSqlRow>(sql, [query.customerId ?? null]);
      const r = rows[0];
      return Result.ok({
        totalOrders: Number(r?.total_orders ?? 0),
        pendingStockCount: Number(r?.pending_stock_count ?? 0),
        confirmedCount: Number(r?.confirmed_count ?? 0),
        shippedCount: Number(r?.shipped_count ?? 0),
        deliveredCount: Number(r?.delivered_count ?? 0),
        rejectedOrCancelledCount: Number(r?.rejected_or_cancelled_count ?? 0),
        confirmedRevenue: Number(r?.confirmed_revenue ?? 0),
      });
    },
  };
}
