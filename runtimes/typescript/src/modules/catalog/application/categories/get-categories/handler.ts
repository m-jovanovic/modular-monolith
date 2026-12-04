import type { DbQueryExecutor, QueryHandler } from "../../../../../common/application/index.js";
import { Result } from "../../../../../common/domain/index.js";
import type { GetCategoriesQuery } from "./query.js";
import type { CategoryResponse } from "./response.js";

interface CategoryRow extends Record<string, unknown> {
  id: string;
  slug: string;
  name: string;
  description: string;
  product_count: number | string;
  created_at_utc: Date | string;
}

export function createGetCategoriesQueryHandler(
  db: DbQueryExecutor,
): QueryHandler<GetCategoriesQuery, readonly CategoryResponse[]> {
  return {
    async handle(_query: GetCategoriesQuery): Promise<Result<readonly CategoryResponse[]>> {
      const sql = `
        SELECT
          c.id,
          c.slug,
          c.name,
          c.description,
          COUNT(p.id)::int AS product_count,
          c.created_at_utc
        FROM catalog.categories c
        LEFT JOIN catalog.products p ON p.category_id = c.id
        GROUP BY c.id, c.slug, c.name, c.description, c.created_at_utc
        ORDER BY c.name ASC
      `;
      const rows = await db.query<CategoryRow>(sql);
      return Result.ok(
        rows.map((r) => ({
          id: r.id,
          slug: r.slug,
          name: r.name,
          description: r.description,
          productCount: Number(r.product_count),
          createdAtUtc: new Date(r.created_at_utc).toISOString(),
        })),
      );
    },
  };
}
