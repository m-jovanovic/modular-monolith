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
  readonly status?: string | null;
  readonly search?: string | null;
  readonly lowStockFirst?: boolean;
  readonly page?: number;
  readonly pageSize?: number;
}

/** Each item has one status. "Low stock" elsewhere (lowStockOnly, isLowStock) also covers what is out of stock. */
const STOCK_STATUS = `(CASE WHEN s.is_discontinued THEN 'Discontinued'
              WHEN s.quantity_on_hand = s.quantity_reserved THEN 'OutOfStock'
              WHEN s.quantity_on_hand - s.quantity_reserved <= s.reorder_threshold THEN 'LowStock'
              ELSE 'InStock' END)`;

export class GetStockItemsQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetStockItemsQuery): Promise<Result<PagedList<StockItemResponse>>> {
    const { page, pageSize, offset } = normalizePaging(query.page, query.pageSize);
    const params: unknown[] = [query.lowStockOnly, pageSize, offset];
    let filters = "";
    const status = query.status?.trim() ?? "";
    if (status !== "") {
      params.push(status);
      filters += ` AND ${STOCK_STATUS} = $${params.length}`;
    }
    const search = query.search?.trim() ?? "";
    if (search !== "") {
      params.push(`%${search}%`);
      filters += ` AND (s.sku || ' ' || s.product_name) COLLATE pg_c_utf8 ILIKE $${params.length}`;
    }
    const lowFirst = query.lowStockFirst === true;
    // The count and the page in one statement: one round trip and one snapshot. A page past the end still
    // returns the count row, with NULL stock columns.
    const sql = `
      SELECT t.total_count, p.*
      FROM (
        SELECT COUNT(*)::int AS total_count
        FROM inventory.stock_items s
        WHERE (NOT $1::boolean OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))${filters}
      ) t
      LEFT JOIN (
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
        WHERE (NOT $1::boolean OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))${filters}
        ORDER BY ${lowFirst ? "is_low_stock DESC, s.product_name ASC, " : ""}s.sku ASC
        LIMIT $2 OFFSET $3
      ) p ON true
      ORDER BY ${lowFirst ? "p.is_low_stock DESC, p.product_name ASC, " : ""}p.sku ASC
    `;
    const rows = await this.db.query<StockSqlRow & { total_count: number }>(sql, params);
    const totalCount = Number(rows[0]?.total_count ?? 0);
    const items = rows.filter((r) => r.id !== null).map(mapStockRow);
    return Result.ok(createPagedList(items, page, pageSize, totalCount));
  }
}

export function registerGetStockItemsEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getStockItemsHandler: GetStockItemsQueryHandler;
  },
): void {
  router.get("/api/inventory/stock", async (c) => {
    const isSet = (name: string): boolean => ["true", "1"].includes((c.req.query(name) ?? "").trim().toLowerCase());

    const result = await deps.getStockItemsHandler.handle({
      lowStockOnly: isSet("lowStockOnly"),
      status: c.req.query("status") ?? null,
      lowStockFirst: isSet("lowStockFirst"),
      search: c.req.query("search") ?? null,
      ...pagingFromQuery((name) => c.req.query(name)),
    });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
