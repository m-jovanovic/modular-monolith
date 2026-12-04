import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  parseJsonBody,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { RestockItemCommand } from "../../application/index.js";
import { INVENTORY_MODIFY_PERMISSION } from "../permissions.js";

export function registerRestockItemEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly restockItemHandler: CommandHandler<RestockItemCommand, void>;
  },
): void {
  router.post(
    "/api/inventory/stock/:productId/restock",
    requirePermission(INVENTORY_MODIFY_PERMISSION),
    async (c) => {
      const productId = c.req.param("productId");
      if (!isValidUuid(productId)) {
        return c.body(null, 404);
      }

      const bodyResult = await parseJsonBody<{
        quantity?: number;
        reference?: string | null;
      }>(c);
      if (bodyResult.isFailure) {
        return resultProblemResponse(c, bodyResult);
      }

      const result = await deps.restockItemHandler.handle({
        productId,
        quantity:
          typeof bodyResult.value.quantity === "number"
            ? bodyResult.value.quantity
            : Number(bodyResult.value.quantity),
        reference: bodyResult.value.reference ?? "",
      });

      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
