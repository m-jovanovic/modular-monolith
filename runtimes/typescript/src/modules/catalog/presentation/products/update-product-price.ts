import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { UpdateProductPriceCommand } from "../../application/index.js";
import { CATALOG_MODIFY_PERMISSION } from "../permissions.js";

export function registerUpdateProductPriceEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly updateProductPriceHandler: CommandHandler<UpdateProductPriceCommand, void>;
  },
): void {
  router.put(
    "/api/catalog/products/:id/price",
    requirePermission(CATALOG_MODIFY_PERMISSION),
    async (c) => {
      const id = c.req.param("id");
      if (!isValidUuid(id)) {
        return c.body(null, 404);
      }

      const bodyResult = await parseJsonBody<{ unitPrice?: number }>(c);
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const result = await deps.updateProductPriceHandler.handle({
        productId: id,
        unitPrice:
          typeof bodyResult.value.unitPrice === "number"
            ? bodyResult.value.unitPrice
            : Number(bodyResult.value.unitPrice),
      });

      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
