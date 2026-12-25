import { type DbQueryExecutor } from "../../../common/database.js";
import { Result } from "../../../common/domain/index.js";
import { CatalogErrors } from "../domain/index.js";
import { mapProductRow, PRODUCT_COLUMNS, type ProductResponse, type ProductSqlRow } from "./product-row.js";
import type { Hono } from "hono";
import { type AppHttpEnv, resultProblemResponse, uuidParam } from "../../../common/web/api-results.js";

export interface GetProductByIdQuery {
  readonly productId: string;
}


export class GetProductByIdQueryHandler {
  public constructor(
    private readonly db: DbQueryExecutor,
  ) {}

  public async handle(query: GetProductByIdQuery): Promise<Result<ProductResponse>> {
    const sql = `
      SELECT ${PRODUCT_COLUMNS}
      FROM catalog.products p
      JOIN catalog.categories c ON c.id = p.category_id
      WHERE p.id = $1::uuid
    `;
    const rows = await this.db.query<ProductSqlRow>(sql, [query.productId]);
    const row = rows[0];
    if (!row) {
      return Result.fail<ProductResponse>(CatalogErrors.productNotFound(query.productId));
    }
    return Result.ok(mapProductRow(row));
  }
}

export function registerGetProductByIdEndpoint(
  router: Hono<AppHttpEnv>,
  deps: {
    readonly getProductByIdHandler: GetProductByIdQueryHandler;
  },
): void {
  router.get("/api/catalog/products/:id", uuidParam("id"), async (c) => {
    const id = c.req.param("id");
    const result = await deps.getProductByIdHandler.handle({ productId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
