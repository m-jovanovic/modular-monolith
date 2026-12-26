import type { DbQueryExecutor } from "../../../common/database.js";
import { Result } from "../../../common/domain/index.js";
import type { Hono } from "hono";
import { type AppHttpEnv, resultProblemResponse } from "../../../common/web/api-results.js";
import { INVENTORY_MODIFY_PERMISSION } from "./permissions.js";

export interface GetInventoryOverviewQuery {
  readonly includePurchaseOrders: boolean;
}

export interface InventoryOverviewResponse {
  readonly quantityOnHand: number;
  readonly quantityReserved: number;
  readonly availableQuantity: number;
  /** Null, like the quantity on order, for a caller who may not read purchase orders. */
  readonly outstandingPurchaseOrderCount: number | null;
  readonly quantityOnOrder: number | null;
}

interface OverviewSqlRow extends Record<string, unknown> {
  on_hand: string;
  reserved: string;
  available: string;
  outstanding: number | null;
  on_order: string | null;
}

export class GetInventoryOverviewQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetInventoryOverviewQuery): Promise<Result<InventoryOverviewResponse>> {
    const [row] = await this.db.query<OverviewSqlRow>(
      `
      SELECT s.on_hand, s.reserved, s.on_hand - s.reserved AS available, p.outstanding, p.on_order
      FROM (
        SELECT COALESCE(SUM(quantity_on_hand), 0)::bigint AS on_hand,
               COALESCE(SUM(quantity_reserved), 0)::bigint AS reserved
        FROM inventory.stock_items
      ) s
      LEFT JOIN (
        SELECT COUNT(*)::int AS outstanding,
               COALESCE(SUM(ordered_quantity - received_quantity), 0)::bigint AS on_order
        FROM inventory.purchase_orders
        WHERE status IN ('Open', 'PartiallyReceived')
      ) p ON $1::boolean
    `,
      [query.includePurchaseOrders],
    );
    return Result.ok({
      quantityOnHand: Number(row!.on_hand),
      quantityReserved: Number(row!.reserved),
      availableQuantity: Number(row!.available),
      outstandingPurchaseOrderCount: row!.outstanding,
      quantityOnOrder: row!.on_order === null ? null : Number(row!.on_order),
    });
  }
}

export function registerGetInventoryOverviewEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getInventoryOverviewHandler: GetInventoryOverviewQueryHandler;
  },
): void {
  router.get("/api/inventory/overview", async (c) => {
    // Stock is public, purchase orders are not: the same rules as their lists.
    const includePurchaseOrders = c.get("principal")?.permissions.has(INVENTORY_MODIFY_PERMISSION) ?? false;
    const result = await deps.getInventoryOverviewHandler.handle({ includePurchaseOrders });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
