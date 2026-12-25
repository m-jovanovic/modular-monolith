import type { PurchaseOrder } from "../domain/index.js";
import type { DbQueryExecutor } from "../../../common/database.js";
import { Result } from "../../../common/domain/index.js";
import { createPagedList, normalizePaging, type PagedList, pagingFromQuery } from "../../../common/kernel.js";
import type { Hono } from "hono";
import { type AppHttpEnv, requirePermission, resultProblemResponse } from "../../../common/web/api-results.js";
import { INVENTORY_MODIFY_PERMISSION } from "./permissions.js";

export interface GetPurchaseOrdersQuery {
  readonly search?: string | null;
  readonly page?: number;
  readonly pageSize?: number;
}

export type PurchaseOrderResponse = PurchaseOrder & {
  readonly sku: string;
  readonly productName: string;
};

export class GetPurchaseOrdersQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetPurchaseOrdersQuery): Promise<Result<PagedList<PurchaseOrderResponse>>> {
    const { page, pageSize, offset } = normalizePaging(query.page, query.pageSize);
    const search = query.search?.trim() ?? "";
    const pattern = search === "" ? [] : [`%${search}%`];
    const joinStock = "JOIN inventory.stock_items s ON s.product_id = p.product_id";
    // The last value is the number that the console shows for a purchase order: PO- and the start of its ID.
    const searchFilter = (placeholder: string): string =>
      search === ""
        ? ""
        : `WHERE (s.sku || ' ' || p.supplier || ' ' || s.product_name || ' PO-' || left(p.id::text, 8)) ILIKE ${placeholder}`;
    const countRows = await this.db.query<{ total: number | string }>(
      `SELECT COUNT(*)::int AS total FROM inventory.purchase_orders p
       ${search === "" ? "" : joinStock} ${searchFilter("$1")}`,
      pattern,
    );
    const totalCount = Number(countRows[0]?.total ?? 0);
    const rows = await this.db.query<PurchaseOrderResponse & Record<string, unknown>>(
      `SELECT p.id, p.product_id AS "productId", s.sku, s.product_name AS "productName", p.supplier,
              p.ordered_quantity AS "orderedQuantity", p.received_quantity AS "receivedQuantity",
              p.status, p.created_at_utc AS "createdAtUtc", p.updated_at_utc AS "updatedAtUtc"
       FROM inventory.purchase_orders p ${joinStock}
       ${searchFilter("$3")}
       ORDER BY p.created_at_utc DESC, p.id DESC
       LIMIT $1 OFFSET $2`,
      [pageSize, offset, ...pattern],
    );
    return Result.ok(createPagedList(rows, page, pageSize, totalCount));
  }
}

export function registerGetPurchaseOrdersEndpoint(
  router: Hono<AppHttpEnv>,
  handler: GetPurchaseOrdersQueryHandler,
): void {
  router.get("/api/inventory/purchase-orders", requirePermission(INVENTORY_MODIFY_PERMISSION), async (c) => {
    const result = await handler.handle({
      search: c.req.query("search") ?? null,
      ...pagingFromQuery((name) => c.req.query(name)),
    });
    if (result.isFailure) return resultProblemResponse(c, result);
    return c.json(result.value);
  });
}
