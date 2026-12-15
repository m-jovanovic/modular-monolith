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
  total_orders: number | string;
  pending_stock_count: number | string;
  confirmed_count: number | string;
  shipped_count: number | string;
  delivered_count: number | string;
  rejected_or_cancelled_count: number | string;
}

interface RevenueSqlRow extends Record<string, unknown> {
  currency: string;
  amount: string;
}

export class GetOrdersOverviewQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetOrdersOverviewQuery): Promise<Result<OrdersOverviewResponse>> {
    const sql = `
      SELECT
        COUNT(*)::int AS total_orders,
        COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_stock_count,
        COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count,
        COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count,
        COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count,
        COUNT(*) FILTER (WHERE status IN ('StockRejected', 'CancellationPending', 'Cancelled'))::int AS rejected_or_cancelled_count
      FROM orders.orders
      WHERE ($1::uuid IS NULL OR customer_id = $1)
    `;
    const rows = await this.db.query<OverviewSqlRow>(sql, [query.customerId ?? null]);
    const r = rows[0];
    const revenue = await this.db.query<RevenueSqlRow>(
      `
      SELECT currency, SUM(total_amount)::text AS amount
      FROM orders.orders
      WHERE ($1::uuid IS NULL OR customer_id = $1) AND status IN ('Confirmed', 'Shipped', 'Delivered')
      GROUP BY currency
      ORDER BY currency
    `,
      [query.customerId ?? null],
    );
    return Result.ok({
      totalOrders: Number(r?.total_orders ?? 0),
      pendingStockCount: Number(r?.pending_stock_count ?? 0),
      confirmedCount: Number(r?.confirmed_count ?? 0),
      shippedCount: Number(r?.shipped_count ?? 0),
      deliveredCount: Number(r?.delivered_count ?? 0),
      rejectedOrCancelledCount: Number(r?.rejected_or_cancelled_count ?? 0),
      confirmedRevenueByCurrency: revenue.map((row) => ({ currency: row.currency, amount: Money.of(row.amount) })),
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
