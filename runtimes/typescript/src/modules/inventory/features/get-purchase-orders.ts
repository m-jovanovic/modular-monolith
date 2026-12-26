import type { PurchaseOrder } from "../domain/index.js";
import type { DbQueryExecutor } from "../../../common/database.js";
import { Result } from "../../../common/domain/index.js";
import { createPagedList, normalizePaging, type PagedList, pagingFromQuery } from "../../../common/kernel.js";
import type { Hono } from "hono";
import { type AppHttpEnv, requirePermission, resultProblemResponse } from "../../../common/web/api-results.js";
import { INVENTORY_MODIFY_PERMISSION } from "./permissions.js";

export interface GetPurchaseOrdersQuery {
  readonly status?: string | null;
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
    const status = query.status?.trim() ?? "";
    const params: unknown[] = [];
    const filters: string[] = [];
    if (status === "Outstanding") {
      filters.push("p.status IN ('Open', 'PartiallyReceived')");
    } else if (status !== "") {
      params.push(status);
      filters.push(`p.status = $${params.length}`);
    }
    const joinStock = "JOIN inventory.stock_items s ON s.product_id = p.product_id";
    if (search !== "") {
      // The last value is the number that the console shows for a purchase order: PO- and the start of its ID.
      params.push(`%${search}%`);
      filters.push(
        `(s.sku || ' ' || p.supplier || ' ' || s.product_name || ' PO-' || left(p.id::text, 8)) COLLATE pg_c_utf8 ILIKE $${params.length}`,
      );
    }
    const where = filters.length > 0 ? `WHERE ${filters.join(" AND ")}` : "";
    const countRows = await this.db.query<{ total: number | string }>(
      `SELECT COUNT(*)::int AS total FROM inventory.purchase_orders p
       ${search === "" ? "" : joinStock} ${where}`,
      params,
    );
    const totalCount = Number(countRows[0]?.total ?? 0);
    const rows = await this.db.query<PurchaseOrderResponse & Record<string, unknown>>(
      `SELECT p.id, p.product_id AS "productId", s.sku, s.product_name AS "productName", p.supplier,
              p.ordered_quantity AS "orderedQuantity", p.received_quantity AS "receivedQuantity",
              p.status, p.created_at_utc AS "createdAtUtc", p.updated_at_utc AS "updatedAtUtc"
       FROM inventory.purchase_orders p ${joinStock}
       ${where}
       ORDER BY p.created_at_utc DESC, p.id DESC
       LIMIT $${params.length + 1} OFFSET $${params.length + 2}`,
      [...params, pageSize, offset],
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
      status: c.req.query("status") ?? null,
      search: c.req.query("search") ?? null,
      ...pagingFromQuery((name) => c.req.query(name)),
    });
    if (result.isFailure) return resultProblemResponse(c, result);
    return c.json(result.value);
  });
}
