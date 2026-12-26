import { type DbQueryExecutor } from "../../../common/database.js";
import { Result } from "../../../common/domain/index.js";
import { InventoryErrors } from "../domain/index.js";
import { mapStockRow, STOCK_COLUMNS, type StockItemResponse, type StockSqlRow } from "./stock-row.js";
import type { Hono } from "hono";
import { type AppHttpEnv, resultProblemResponse, uuidParam } from "../../../common/web/api-results.js";

export interface GetStockByProductQuery {
  readonly productId: string;
}

export class GetStockByProductQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetStockByProductQuery): Promise<Result<StockItemResponse>> {
    const sql = `
      SELECT ${STOCK_COLUMNS}
      FROM inventory.stock_items s
      WHERE s.product_id = $1::uuid
    `;
    const rows = await this.db.query<StockSqlRow>(sql, [query.productId]);
    const row = rows[0];
    if (!row) {
      return Result.fail<StockItemResponse>(InventoryErrors.stockItemNotFound(query.productId));
    }
    return Result.ok(mapStockRow(row));
  }
}

export function registerGetStockByProductEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getStockByProductHandler: GetStockByProductQueryHandler;
  },
): void {
  router.get("/api/inventory/stock/:productId", uuidParam("productId"), async (c) => {
    const productId = c.req.param("productId");
    const result = await deps.getStockByProductHandler.handle({ productId });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
