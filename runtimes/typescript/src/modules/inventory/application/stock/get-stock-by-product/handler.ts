import type { DbQueryExecutor, QueryHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { InventoryErrors } from "../../../domain/index.js";
import { type StockSqlRow, mapStockRow } from "../../abstractions/stock-row.js";
import type { StockItemResponse } from "../get-stock-items/response.js";
import type { GetStockByProductQuery } from "./query.js";

export function createGetStockByProductQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetStockByProductQuery, StockItemResponse> {
  return {
    async handle(query: GetStockByProductQuery): Promise<Result<StockItemResponse>> {
      const sql = `
        SELECT
          s.id,
          s.product_id,
          s.sku,
          s.product_name,
          s.quantity_on_hand,
          s.quantity_reserved,
          (s.quantity_on_hand - s.quantity_reserved) AS available_quantity,
          s.reorder_threshold,
          ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) AS is_low_stock,
          s.is_discontinued,
          s.updated_at_utc
        FROM inventory.stock_items s
        WHERE s.product_id = $1::uuid
      `;
      const rows = await db.query<StockSqlRow>(sql, [query.productId]);
      const row = rows[0];
      if (!row) {
        return Result.fail<StockItemResponse>(InventoryErrors.stockItemNotFound(query.productId));
      }
      return Result.ok(mapStockRow(row));
    },
  };
}
