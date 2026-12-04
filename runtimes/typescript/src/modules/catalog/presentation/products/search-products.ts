import type { Hono } from "hono";
import type { PagedList, QueryHandler } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { ProductResponse, SearchProductsQuery } from "../../application/index.js";

export function registerSearchProductsEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly searchProductsHandler: QueryHandler<SearchProductsQuery, PagedList<ProductResponse>>;
  },
): void {
  router.get("/api/catalog/products", async (c) => {
    const search = c.req.query("search") ?? null;
    const categoryId = c.req.query("categoryId") ?? null;
    const status = c.req.query("status") ?? null;
    const pageRaw = c.req.query("page");
    const pageSizeRaw = c.req.query("pageSize");

    const page = pageRaw ? Number.parseInt(pageRaw, 10) : 1;
    const pageSize = pageSizeRaw ? Number.parseInt(pageSizeRaw, 10) : 25;

    const result = await deps.searchProductsHandler.handle({
      searchTerm: search,
      categoryId,
      status,
      page: Number.isFinite(page) ? page : 1,
      pageSize: Number.isFinite(pageSize) ? pageSize : 25,
    });

    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
