import type { DbQueryExecutor, QueryHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { type StockSqlRow, mapStockRow } from "../../abstractions/stock-row.js";
import type { GetStockItemsQuery } from "./query.js";
import type { StockItemResponse } from "./response.js";

export function createGetStockItemsQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetStockItemsQuery, readonly StockItemResponse[]> {
  return {
    async handle(query: GetStockItemsQuery): Promise<Result<readonly StockItemResponse[]>> {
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
        WHERE (NOT $1::boolean OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))
        ORDER BY s.sku ASC
      `;
      const rows = await db.query<StockSqlRow>(sql, [query.lowStockOnly]);
      return Result.ok(rows.map(mapStockRow));
    },
  };
}
