import type { PurchaseOrder } from "../domain/index.js";
import type { DbQueryExecutor } from "../../../common/application/index.js";
import { Result } from "../../../common/domain/index.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, requirePermission, resultProblemResponse } from "../../../common/presentation/index.js";
import { INVENTORY_MODIFY_PERMISSION } from "./permissions.js";

export type GetPurchaseOrdersQuery = Record<string, never>;

export type PurchaseOrderResponse = PurchaseOrder & {
  readonly sku: string;
  readonly productName: string;
};

export class GetPurchaseOrdersQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(_query: GetPurchaseOrdersQuery): Promise<Result<readonly PurchaseOrderResponse[]>> {
    const rows = await this.db.query<PurchaseOrderResponse & Record<string, unknown>>(
      `SELECT p.id, p.product_id AS "productId", s.sku, s.product_name AS "productName", p.supplier,
              p.ordered_quantity AS "orderedQuantity", p.received_quantity AS "receivedQuantity",
              p.status, p.created_at_utc AS "createdAtUtc", p.updated_at_utc AS "updatedAtUtc"
       FROM inventory.purchase_orders p JOIN inventory.stock_items s ON s.product_id = p.product_id
       ORDER BY p.created_at_utc DESC, p.id DESC`,
    );
    return Result.ok(rows);
  }
}

export function registerGetPurchaseOrdersEndpoint(
  router: Hono<OrbitHttpEnv>,
  handler: GetPurchaseOrdersQueryHandler,
): void {
  router.get("/api/inventory/purchase-orders", requirePermission(INVENTORY_MODIFY_PERMISSION), async (c) => {
    const result = await handler.handle({});
    if (result.isFailure) return resultProblemResponse(c, result);
    return c.json(result.value);
  });
}
