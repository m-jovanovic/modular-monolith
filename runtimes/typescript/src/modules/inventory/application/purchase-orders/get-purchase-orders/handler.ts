import type { DbQueryExecutor, QueryHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { GetPurchaseOrdersQuery } from "./query.js";
import type { PurchaseOrderResponse } from "./response.js";

export function createGetPurchaseOrdersQueryHandler(db: DbQueryExecutor): QueryHandler<GetPurchaseOrdersQuery, readonly PurchaseOrderResponse[]> {
  return {
    async handle() {
      const rows = await db.query<PurchaseOrderResponse & Record<string, unknown>>(
        `SELECT p.id, p.product_id AS "productId", s.sku, s.product_name AS "productName", p.supplier,
                p.ordered_quantity AS "orderedQuantity", p.received_quantity AS "receivedQuantity",
                p.status, p.created_at_utc AS "createdAtUtc", p.updated_at_utc AS "updatedAtUtc"
         FROM inventory.purchase_orders p JOIN inventory.stock_items s ON s.product_id = p.product_id
         ORDER BY p.created_at_utc DESC, p.id DESC`,
      );
      return Result.ok(rows);
    },
  };
}
