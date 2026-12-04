import type { Hono } from "hono";
import { type QueryHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { GetProductByIdQuery, ProductResponse } from "../../application/index.js";

export function registerGetProductByIdEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly getProductByIdHandler: QueryHandler<GetProductByIdQuery, ProductResponse>;
  },
): void {
  router.get("/api/catalog/products/:id", async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) {
      return c.body(null, 404);
    }

    const result = await deps.getProductByIdHandler.handle({ productId: id });
    if (result.isFailure) {
      return resultProblemResponse(c, result);
    }
    return c.json(result.value, 200);
  });
}
