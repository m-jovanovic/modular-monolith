export interface OrdersOverviewResponse {
  readonly totalOrders: number;
  readonly pendingStockCount: number;
  readonly confirmedCount: number;
  readonly shippedCount: number;
  readonly deliveredCount: number;
  readonly rejectedOrCancelledCount: number;
  readonly confirmedRevenue: number;
}
