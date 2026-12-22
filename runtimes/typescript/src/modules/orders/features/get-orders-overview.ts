import type { DbQueryExecutor } from "../../../common/database.js";
import { Money, Result } from "../../../common/domain/index.js";
import type { Hono } from "hono";
import { type AppHttpEnv, requirePermission, resultProblemResponse } from "../../../common/web/api-results.js";
import { ORDERS_MANAGE_PERMISSION, ORDERS_READ_PERMISSION } from "./permissions.js";

export interface GetOrdersOverviewQuery {
  readonly customerId?: string | null;
}

export interface OrdersOverviewResponse {
  readonly totalOrders: number;
  readonly pendingStockCount: number;
  readonly confirmedCount: number;
  readonly shippedCount: number;
  readonly deliveredCount: number;
  readonly rejectedOrCancelledCount: number;
  /** Revenue per currency: amounts in different currencies are never added together. */
  readonly confirmedRevenueByCurrency: readonly CurrencyAmountResponse[];
}

export interface CurrencyAmountResponse {
  readonly currency: string;
  readonly amount: Money;
}

interface OverviewSqlRow extends Record<string, unknown> {
  currency: string;
  total_orders: number;
  pending_stock_count: number;
  confirmed_count: number;
  shipped_count: number;
  delivered_count: number;
  rejected_or_cancelled_count: number;
  confirmed_revenue: string | null;
}

export class GetOrdersOverviewQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetOrdersOverviewQuery): Promise<Result<OrdersOverviewResponse>> {
    const customerId = query.customerId ?? null;
    // One row per currency, so the counts and the revenue come out of one pass over the orders.
    const rows = await this.db.query<OverviewSqlRow>(
      `
      SELECT
        currency,
        COUNT(*)::int AS total_orders,
        COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_stock_count,
        COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count,
        COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count,
        COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count,
        COUNT(*) FILTER (WHERE status IN ('StockRejected', 'CancellationPending', 'Cancelled'))::int AS rejected_or_cancelled_count,
        (SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')))::text AS confirmed_revenue
      FROM orders.orders
      ${customerId === null ? "" : "WHERE customer_id = $1::uuid"}
      GROUP BY currency
      ORDER BY currency
    `,
      customerId === null ? [] : [customerId],
    );
    const total = (count: (row: OverviewSqlRow) => number): number => rows.reduce((sum, row) => sum + count(row), 0);
    return Result.ok({
      totalOrders: total((r) => r.total_orders),
      pendingStockCount: total((r) => r.pending_stock_count),
      confirmedCount: total((r) => r.confirmed_count),
      shippedCount: total((r) => r.shipped_count),
      deliveredCount: total((r) => r.delivered_count),
      rejectedOrCancelledCount: total((r) => r.rejected_or_cancelled_count),
      confirmedRevenueByCurrency: rows.flatMap((r) =>
        r.confirmed_revenue === null ? [] : [{ currency: r.currency, amount: Money.of(r.confirmed_revenue) }],
      ),
    });
  }
}

export function registerGetOrdersOverviewEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getOrdersOverviewHandler: GetOrdersOverviewQueryHandler;
  },
): void {
  router.get("/api/orders/overview", requirePermission(ORDERS_READ_PERMISSION), async (c) => {
    const principal = c.get("principal");
    if (!principal) return c.body(null, 401);
    const customerId = principal.permissions.has(ORDERS_MANAGE_PERMISSION) ? null : principal.userId;
    const result = await deps.getOrdersOverviewHandler.handle({ customerId });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
