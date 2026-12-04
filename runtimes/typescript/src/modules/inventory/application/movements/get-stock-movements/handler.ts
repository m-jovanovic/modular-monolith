import {
  type DbQueryExecutor,
  type QueryHandler,
  isValidUuid,
} from "../../../../../common/application/index.js";
import { Errors, Result } from "../../../../../common/domain/index.js";
import type { GetStockMovementsQuery } from "./query.js";
import type { StockMovementResponse } from "./response.js";

interface MovementSqlRow extends Record<string, unknown> {
  id: string;
  product_id: string;
  sku: string;
  movement_type: string;
  quantity_delta: number | string;
  reference: string;
  occurred_at_utc: Date | string;
}

export function createGetStockMovementsQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetStockMovementsQuery, readonly StockMovementResponse[]> {
  return {
    async handle(
      query: GetStockMovementsQuery,
    ): Promise<Result<readonly StockMovementResponse[]>> {
      const limit = Math.min(200, Math.max(1, Math.trunc(query.limit ?? 50)));
      const productId =
        query.productId && query.productId.trim().length > 0 ? query.productId.trim() : null;
      if (productId !== null && !isValidUuid(productId)) {
        return Result.fail<readonly StockMovementResponse[]>(
          Errors.validation([
            Errors.validationItem("ProductId.Invalid", "productId must be a valid UUID."),
          ]),
        );
      }

      const sql = `
        SELECT
          m.id,
          m.product_id,
          m.sku,
          m.movement_type,
          m.quantity_delta,
          m.reference,
          m.occurred_at_utc
        FROM inventory.stock_movements m
        WHERE ($1::uuid IS NULL OR m.product_id = $1::uuid)
        ORDER BY m.occurred_at_utc DESC
        LIMIT $2
      `;
      const rows = await db.query<MovementSqlRow>(sql, [productId, limit]);
      return Result.ok(
        rows.map((m) => ({
          id: m.id,
          productId: m.product_id,
          sku: m.sku,
          movementType: m.movement_type,
          quantityDelta: Number(m.quantity_delta),
          reference: m.reference,
          occurredAtUtc: new Date(m.occurred_at_utc).toISOString(),
        })),
      );
    },
  };
}
