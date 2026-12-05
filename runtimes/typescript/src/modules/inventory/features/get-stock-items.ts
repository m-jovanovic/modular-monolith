import type { StockItemResponse } from "./stock-row.js";
import type { DbQueryExecutor } from "../../../common/application/index.js";
import { Result } from "../../../common/domain/index.js";
import { mapStockRow, type StockSqlRow } from "./stock-row.js";
export type { StockItemResponse } from "./stock-row.js";
import type { Hono } from "hono";
import { type OrbitHttpEnv, resultProblemResponse } from "../../../common/presentation/index.js";

export interface GetStockItemsQuery {
  readonly lowStockOnly: boolean;
}


export class GetStockItemsQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetStockItemsQuery): Promise<Result<readonly StockItemResponse[]>> {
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
    const rows = await this.db.query<StockSqlRow>(sql, [query.lowStockOnly]);
    return Result.ok(rows.map(mapStockRow));
  }
}

export function registerGetStockItemsEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getStockItemsHandler: GetStockItemsQueryHandler;
  },
): void {
  router.get("/api/inventory/stock", async (c) => {
    const lowStockRaw = (c.req.query("lowStockOnly") ?? "false").trim().toLowerCase();
    const lowStockOnly = lowStockRaw === "true" || lowStockRaw === "1";

    const result = await deps.getStockItemsHandler.handle({ lowStockOnly });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
