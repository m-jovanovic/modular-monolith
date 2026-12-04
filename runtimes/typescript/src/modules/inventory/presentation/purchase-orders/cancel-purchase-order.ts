import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import { type OrbitHttpEnv, requirePermission, resultProblemResponse } from "../../../../common/presentation/index.js";
import type { CancelPurchaseOrderCommand } from "../../application/index.js";
import { INVENTORY_MODIFY_PERMISSION } from "../permissions.js";

export function registerCancelPurchaseOrderEndpoint(
  router: Hono<OrbitHttpEnv>,
  handler: CommandHandler<CancelPurchaseOrderCommand, void>,
): void {
  router.post("/api/inventory/purchase-orders/:id/cancel", requirePermission(INVENTORY_MODIFY_PERMISSION), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) return c.body(null, 404);
    const result = await handler.handle({ id });
    if (result.isFailure) return resultProblemResponse(c, result);
    return c.body(null, 204);
  });
}
