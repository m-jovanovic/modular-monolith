import type { Hono } from "hono";
import { type CommandHandler, isValidUuid } from "../../../../common/application/index.js";
import { type OrbitHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../../common/presentation/index.js";
import type { ReceivePurchaseOrderCommand } from "../../application/index.js";
import { INVENTORY_MODIFY_PERMISSION } from "../permissions.js";

export function registerReceivePurchaseOrderEndpoint(
  router: Hono<OrbitHttpEnv>,
  handler: CommandHandler<ReceivePurchaseOrderCommand, void>,
): void {
  router.post("/api/inventory/purchase-orders/:id/receive", requirePermission(INVENTORY_MODIFY_PERMISSION), async (c) => {
    const id = c.req.param("id");
    if (!isValidUuid(id)) return c.body(null, 404);
    const body = await parseJsonBody<{ receiptReference: string; quantity: number }>(c);
    if (body.isFailure) return resultProblemResponse(c, body);
    const result = await handler.handle({ ...body.value, id });
    if (result.isFailure) return resultProblemResponse(c, result);
    return c.body(null, 204);
  });
}
