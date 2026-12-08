import type { StockItemResponse } from "./stock-row.js";
import type { DbQueryExecutor } from "../../../common/database.js";
import { Result } from "../../../common/domain/index.js";
import { createPagedList, normalizePaging, type PagedList, pagingFromQuery } from "../../../common/kernel.js";
import { mapStockRow, type StockSqlRow } from "./stock-row.js";
export type { StockItemResponse } from "./stock-row.js";
import type { Hono } from "hono";
import { type AppHttpEnv, resultProblemResponse } from "../../../common/web/api-results.js";

export interface GetStockItemsQuery {
  readonly lowStockOnly: boolean;
  readonly page?: number;
  readonly pageSize?: number;
}


export class GetStockItemsQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetStockItemsQuery): Promise<Result<PagedList<StockItemResponse>>> {
    const { page, pageSize, offset } = normalizePaging(query.page, query.pageSize);
    const countRows = await this.db.query<{ total: number | string }>(
      `SELECT COUNT(*)::int AS total
       FROM inventory.stock_items s
       WHERE (NOT $1::boolean OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))`,
      [query.lowStockOnly],
    );
    const totalCount = Number(countRows[0]?.total ?? 0);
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
      LIMIT $2 OFFSET $3
    `;
    const rows = await this.db.query<StockSqlRow>(sql, [query.lowStockOnly, pageSize, offset]);
    return Result.ok(createPagedList(rows.map(mapStockRow), page, pageSize, totalCount));
  }
}

export function registerGetStockItemsEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getStockItemsHandler: GetStockItemsQueryHandler;
  },
): void {
  router.get("/api/inventory/stock", async (c) => {
    const lowStockRaw = (c.req.query("lowStockOnly") ?? "false").trim().toLowerCase();
    const lowStockOnly = lowStockRaw === "true" || lowStockRaw === "1";

    const result = await deps.getStockItemsHandler.handle({
      lowStockOnly,
      ...pagingFromQuery((name) => c.req.query(name)),
    });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
