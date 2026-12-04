import type { Hono } from "hono";
import { type CommandHandler } from "../../../../common/application/index.js";
import { type OrbitHttpEnv, parseJsonBody, requirePermission, resultProblemResponse } from "../../../../common/presentation/index.js";
import type { CreatePurchaseOrderCommand } from "../../application/index.js";
import { INVENTORY_MODIFY_PERMISSION } from "../permissions.js";

export function registerCreatePurchaseOrderEndpoint(
  router: Hono<OrbitHttpEnv>,
  handler: CommandHandler<CreatePurchaseOrderCommand, string>,
): void {
  router.post("/api/inventory/purchase-orders", requirePermission(INVENTORY_MODIFY_PERMISSION), async (c) => {
    const body = await parseJsonBody<{ productId: string; supplier: string; quantity: number }>(c);
    if (body.isFailure) return resultProblemResponse(c, body);
    const result = await handler.handle(body.value);
    if (result.isFailure) return resultProblemResponse(c, result);
    return c.json({ purchaseOrderId: result.value }, 201);
  });
}
