import type { DbQueryExecutor, QueryHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import { CatalogErrors } from "../../../domain/index.js";
import { type ProductSqlRow, mapProductRow } from "../../abstractions/product-row.js";
import type { GetProductByIdQuery } from "./query.js";
import type { ProductResponse } from "./response.js";

export function createGetProductByIdQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetProductByIdQuery, ProductResponse> {
  return {
    async handle(query: GetProductByIdQuery): Promise<Result<ProductResponse>> {
      const sql = `
        SELECT
          p.id,
          p.category_id,
          c.name AS category_name,
          p.sku,
          p.name,
          p.description,
          p.unit_price,
          p.currency,
          p.weight_grams,
          p.initial_stock_quantity,
          p.reorder_threshold,
          p.status,
          p.created_at_utc,
          p.updated_at_utc
        FROM catalog.products p
        JOIN catalog.categories c ON c.id = p.category_id
        WHERE p.id = $1::uuid
      `;
      const rows = await db.query<ProductSqlRow>(sql, [query.productId]);
      const row = rows[0];
      if (!row) {
        return Result.fail<ProductResponse>(CatalogErrors.productNotFound(query.productId));
      }
      return Result.ok(mapProductRow(row));
    },
  };
}
