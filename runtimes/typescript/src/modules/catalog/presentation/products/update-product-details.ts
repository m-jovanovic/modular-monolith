import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { UpdateProductDetailsCommand } from "../../application/index.js";
import { CATALOG_MODIFY_PERMISSION } from "../permissions.js";

export function registerUpdateProductDetailsEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly updateProductDetailsHandler: CommandHandler<UpdateProductDetailsCommand, void>;
  },
): void {
  router.put(
    "/api/catalog/products/:id",
    requirePermission(CATALOG_MODIFY_PERMISSION),
    async (c) => {
      const id = c.req.param("id");
      if (!isValidUuid(id)) {
        return c.body(null, 404);
      }

      const bodyResult = await parseJsonBody<{
        name?: string;
        description?: string | null;
        weightGrams?: number;
      }>(c);
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const result = await deps.updateProductDetailsHandler.handle({
        productId: id,
        name: bodyResult.value.name ?? "",
        description: bodyResult.value.description ?? "",
        weightGrams:
          typeof bodyResult.value.weightGrams === "number"
            ? bodyResult.value.weightGrams
            : Number(bodyResult.value.weightGrams),
      });

      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
