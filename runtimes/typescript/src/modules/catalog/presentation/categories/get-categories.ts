import type { Hono } from "hono";
import type { QueryHandler } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { CategoryResponse, GetCategoriesQuery } from "../../application/index.js";

export function registerGetCategoriesEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getCategoriesHandler: QueryHandler<GetCategoriesQuery, readonly CategoryResponse[]>;
  },
): void {
  router.get("/api/catalog/categories", async (c) => {
    const result = await deps.getCategoriesHandler.handle({});
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
