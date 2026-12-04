import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import {
  type OrbitHttpEnv,
  requirePermission,
  resultProblemResponse,
} from "../../../../common/presentation/index.js";
import type { DiscontinueProductCommand } from "../../application/index.js";
import { CATALOG_MODIFY_PERMISSION } from "../permissions.js";

export function registerDiscontinueProductEndpoint(
  router: Hono<OrbitHttpEnv>,
  deps: {
    readonly discontinueProductHandler: CommandHandler<DiscontinueProductCommand, void>;
  },
): void {
  router.post(
    "/api/catalog/products/:id/discontinue",
    requirePermission(CATALOG_MODIFY_PERMISSION),
    async (c) => {
      const id = c.req.param("id");
      if (!isValidUuid(id)) {
        return c.body(null, 404);
      }

      const result = await deps.discontinueProductHandler.handle({ productId: id });
      if (result.isFailure) {
        return resultProblemResponse(c, result);
      }
      return c.body(null, 204);
    },
  );
}
